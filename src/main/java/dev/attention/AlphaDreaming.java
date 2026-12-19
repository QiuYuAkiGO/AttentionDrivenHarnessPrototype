package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 阶段 3B Dreaming：按受众登记已确认事实、空闲成批整理、暂存发布并在单事务内切换活动代。
 *
 * <p>归类标签与 3A 共用 {@code alpha_classification}；入站顺序由 {@code alpha_inbound} 唯一确定。
 */
final class AlphaDreaming {
  private static final int BATCH = 32;
  private static final long IDLE_TRIGGER = Duration.ofSeconds(60).toNanos();
  private static final long OLDEST_TRIGGER = Duration.ofSeconds(600).toNanos();
  private static final Set<String> LABELS = Set.of("FACT", "MIXED", "QUESTION", "TASK");
  private static final Set<String> STATUS_FIELDS = Set.of("op", "account_id", "chat_type", "chat_id");

  /** 受众目录与已发布水位。 */
  record Audience(String scopeKey, String character, String stream, String conversation,
      long factWatermark, long committedSeq, int revision, String activeGeneration,
      String state, long firstSeen) {}

  /** 一条按入站顺序等待提交的受众事件。 */
  record Inbound(String scopeKey, String eventKey, long inboundSeq, String kind,
      String recordId, Long recordRev, String targetId, Long targetRev,
      long arrivedAt, Integer codepoints, boolean ready, boolean consumed) {}

  /** 已分配受众序号、尚未被发布代消费的事实变更。 */
  record Change(String scopeKey, long seq, String eventKey, String kind, String recordId,
      long recordRev, String targetId, Long targetRev, long arrivedAt, Integer codepoints) {}

  /** 一次批次冻结的输入。 */
  record Frozen(String scopeKey, String generationId, String baseGeneration, int revision,
      long throughSeq, long factWatermark, long inboundSeq, Instant occurredAt, String conversation) {}

  private record Materials(Map<AlphaEvidence.Ref, String> text, Map<AlphaEvidence.Ref, Integer> lengths) {}

  private record Publication(Map<String, Rendered> pages, Map<String, AlphaEvidence.Ref> receipts) {}

  /** 一条模型给出的单行事实及其全部原始出处。 */
  record Fact(String text, List<AlphaEvidence.Ref> refs) {}

  /** 模型整理出的专题页。 */
  record Page(String name, String title, String description, List<Fact> facts, List<String> links) {}

  /** 已渲染的页面字节及其提交依赖。 */
  record Rendered(String name, String kind, String markdown, List<AlphaEvidence.Ref> sourceRefs,
      JsonNode page, String description) {
    /** 目录页在子页回执到齐后补全直接依赖。 */
    Rendered withSourceRefs(List<AlphaEvidence.Ref> refs) {
      return new Rendered(name, kind, markdown, refs, page, description);
    }
  }

  /** 目录项：专题页或下一层目录分片，携带其覆盖的首末专题名。 */
  record IndexItem(String name, String description, String firstTopic, String lastTopic,
      AlphaEvidence.Ref ref) {}

  /** 后台整理任务的状态。 */
  private static final class Job {
    final Frozen frozen;
    String phase = "analyze";
    Future<String> future;
    Future<Materials> loading;
    Future<Publication> publishing;
    final Thread owner = Thread.currentThread();
    volatile FutureTask<?> checkpoint;
    JsonNode notes;
    List<AlphaEvidence.Ref> liveRefs = List.of();
    Map<AlphaEvidence.Ref, String> materials = new LinkedHashMap<>();
    boolean stale;
    final long lease;

    Job(Frozen frozen, long lease) {
      this.frozen = frozen;
      this.lease = lease;
    }

    /** 暂存和逐页回执必须按序落账。恢复时已经在写线程上，运行期由 tick 确认。 */
    <T> T onWriter(Callable<T> work) throws InterruptedException, SQLException {
      if (Thread.interrupted()) throw new InterruptedException();
      var task = new FutureTask<>(work);
      if (Thread.currentThread() == owner) task.run();
      else checkpoint = task;
      try {
        return task.get(30, TimeUnit.SECONDS);
      } catch (TimeoutException timeout) {
        task.cancel(false);
        throw new BuildFailure("CHECKPOINT_TIMEOUT", frozen.generationId());
      } catch (ExecutionException failure) {
        if (failure.getCause() instanceof SQLException sql) throw sql;
        if (failure.getCause() instanceof RuntimeException error) throw error;
        throw new IllegalStateException(failure.getCause());
      } finally {
        checkpoint = null;
      }
    }
  }

  private final AlphaConfig config;
  private final AlphaLedger ledger;
  private final AlphaMemory memory;
  private final AlphaModel model;
  private final String stream;
  private final Map<String, String> workerState = new HashMap<>();
  private final Map<String, Long> retryAfterNanos = new HashMap<>();
  private final Map<String, Long> acceptedNanos = new HashMap<>();
  private final Map<String, Integer> failures = new HashMap<>();
  private Job current;
  private String lastScope;
  private long lease;
  private long idleSince = System.nanoTime();
  private boolean idleKnown;

  /** 建立绑定当前角色与 Memory 流的后台整理器。 */
  AlphaDreaming(AlphaConfig config, AlphaLedger ledger, AlphaMemory memory, AlphaModel model, String stream) {
    this.config = config;
    this.ledger = ledger;
    this.memory = memory;
    this.model = model;
    this.stream = stream;
  }

  /** 按共享契约计算受众目录键：角色、流、规范会话以 LF 连接后的 SHA-256。 */
  static String scopeKey(String character, String stream, String conversation) {
    try {
      var digest = MessageDigest.getInstance("SHA-256")
          .digest((character + "\n" + stream + "\n" + conversation).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
  }

  /** 首次接受原消息时按其规范会话登记入站顺序。 */
  void onMessageAccepted(AlphaEvent event, String key) throws SQLException {
    String conversation = event.conversation();
    String scope = ensureAudience(conversation);
    long arrived = System.currentTimeMillis();
    Long inbound = ledger.inboundSeq(key);
    if (inbound == null) return;
    Integer codepoints = codePoints(event.content());
    ledger.update("""
        INSERT OR IGNORE INTO wiki_inbound
          (scope_key,event_key,inbound_seq,kind,arrived_at,codepoints,ready,consumed)
        VALUES (?,?,?,?,?,?,0,0)
        """, scope, key, inbound, "MESSAGE", arrived, codepoints);
    acceptedNanos.putIfAbsent(arrivalKey(scope, key), System.nanoTime());
  }

  /**
   * 从受信渠道校验并冻结的撤权路径读取授权键，未决请求尚无回执可用。
   * @param path 账本中的控制路径
   * @return 被撤销的授权键，其他操作返回空值
   */
  private static String revokedGrant(String path) {
    String prefix = AlphaControl.GRANTS + "/";
    String suffix = "/revoke";
    return path.startsWith(prefix) && path.endsWith(suffix) && path.length() > prefix.length() + suffix.length()
        ? path.substring(prefix.length(), path.length() - suffix.length()) : null;
  }

  /**
   * 在持久回执或启动重放事务中补齐撤权变更，保留首次入站次序及已有消费状态。
   * @param key 撤权事件键
   * @param grantId 路径中的授权键
   * @param grant 原始授权的目标受众和来源修订
   * @throws SQLException 无法确认入站登记时保留映射，交由账本回滚
   */
  private void confirmRevoke(String key, String grantId, Grant grant) throws SQLException {
    // 旧进程可能只保存了待对账命令，补行时也必须沿用其最初的入站序号。
    try (var sql = ledger.connection().prepareStatement("""
        INSERT INTO wiki_inbound
          (scope_key,event_key,inbound_seq,kind,arrived_at,record_id,record_rev,target_id,target_rev,ready)
        SELECT ?,event_key,global_seq,'INVALIDATION',CAST(unixepoch(received_at,'subsec')*1000 AS INTEGER),
               ?,?,?,?,1 FROM alpha_inbound WHERE event_key=?
        ON CONFLICT(scope_key,event_key) DO UPDATE SET
          record_id=excluded.record_id, record_rev=excluded.record_rev,
          target_id=excluded.target_id, target_rev=excluded.target_rev, ready=1
        """)) {
      sql.setString(1, grant.scope());
      sql.setString(2, grant.recordId());
      sql.setLong(3, grant.revision());
      sql.setString(4, grant.recordId());
      sql.setLong(5, grant.revision());
      sql.setString(6, key);
      if (sql.executeUpdate() != 1) throw new SQLException("撤权事件缺少入站次序");
    }
    ledger.update("DELETE FROM wiki_grant WHERE grant_id=?", grantId);
  }

  /** 首次接受控制命令时登记其影响的受众与变更类型。 */
  void onControlAccepted(AlphaControl control) throws SQLException {
    Long inbound = ledger.inboundSeq(control.key());
    if (inbound == null) return;
    String path = control.path();
    String grantId = revokedGrant(path);
    if (grantId != null) {
      var grant = grant(grantId);
      if (grant == null) return;
      enqueue(grant.scope(), control.key(), inbound, "INVALIDATION", null);
      return;
    }
    if (path.equals(AlphaControl.GRANTS)) {
      String target = control.request().path("target_conversation_id").asText();
      if (!config.allowsConversation(target)) return;
      String scope = ensureAudience(target);
      enqueue(scope, control.key(), inbound, "SOURCE", null);
      return;
    }
    if (path.equals(AlphaControl.CORRECTIONS)) {
      String kind = "RETRACT".equals(control.request().path("operation").asText())
          ? "INVALIDATION" : "SOURCE";
      Integer codepoints = kind.equals("INVALIDATION") ? null
          : codePoints(control.request().path("content").asText(""));
      String scope = ensureAudience(control.event().conversation());
      enqueue(scope, control.key(), inbound, kind, codepoints);
    }
  }

  /** 已拿到持久回执后补齐受影响受众的精确引用与就绪标记。 */
  void onDurable(AlphaLedger.Entry entry) throws SQLException {
    if (entry.key().startsWith("msg:")) {
      String conversation = conversationOf(entry.request());
      String scope = ensureAudience(conversation);
      String record = entry.details().path("record_id").asText();
      long revision = entry.details().path("revision").asLong();
      ledger.update("""
          UPDATE wiki_inbound SET record_id=?, record_rev=?, ready=1
           WHERE scope_key=? AND event_key=?
          """, record, revision, scope, entry.key());
      return;
    }
    String path = entry.path();
    JsonNode request = Json.parse(entry.request());
    if (path.equals(AlphaControl.CORRECTIONS)) {
      String conversation = conversationOf(entry.request());
      String scope = ensureAudience(conversation);
      String record = entry.details().path("record_id").asText();
      long revision = entry.details().path("revision").asLong();
      String kind = "RETRACT".equals(request.path("operation").asText())
          ? "INVALIDATION" : "SOURCE";
      if (kind.equals("INVALIDATION")) {
        ledger.update("""
            UPDATE wiki_inbound SET record_id=?, record_rev=?, target_id=?, target_rev=?, ready=1
             WHERE scope_key=? AND event_key=?
            """, record, revision, record, revision, scope, entry.key());
      } else {
        Integer codepoints = codePoints(request.path("content").asText(""));
        ledger.update("""
            UPDATE wiki_inbound SET record_id=?, record_rev=?, codepoints=?, ready=1
             WHERE scope_key=? AND event_key=?
            """, record, revision, codepoints, scope, entry.key());
      }
      return;
    }
    if (path.startsWith(AlphaControl.GRANTS) && !path.endsWith("/revoke")) {
      String target = request.path("target_conversation_id").asText();
      String scope = ensureAudience(target);
      String record = request.path("source_ref").path("record_id").asText();
      long revision = request.path("source_ref").path("revision").asLong();
      ledger.update("""
          UPDATE wiki_inbound SET record_id=?, record_rev=?, ready=1
           WHERE scope_key=? AND event_key=?
          """, record, revision, scope, entry.key());
      String grantId = entry.details().path("grant_id").asText();
      if (!grantId.isBlank()) {
        ledger.update("INSERT OR REPLACE INTO wiki_grant VALUES (?,?,?,?)",
            grantId, scope, record, revision);
      }
      return;
    }
    String grantId = revokedGrant(path);
    if (grantId != null) {
      var grant = grant(grantId);
      if (grant != null) confirmRevoke(entry.key(), grantId, grant);
    }
  }

  /** 前台到达时撤销后台提交资格并让出推理槽；迟到回执按租约代际丢弃。 */
  void preempt() throws SQLException {
    lease++;
    Job job = current;
    if (job != null && !job.stale) {
      job.stale = true;
      // 主动关闭后台请求的连接，前台不必等待其 HTTP 响应。
      if (job.loading != null) job.loading.cancel(true);
      if (job.future != null) job.future.cancel(true);
      if (job.publishing != null) job.publishing.cancel(true);
      // 被撤销的暂存代不能在重启时被当作尚待恢复的合法发布。
      ledger.update("UPDATE wiki_generation SET state='ABANDONED', detail='PREEMPTED' WHERE generation_id=?",
          job.frozen.generationId());
      // 被抢占的构建不立即重排，给前台一个完整的单槽让出窗口。
      retryAfterNanos.put(job.frozen.scopeKey(),
          System.nanoTime() + Duration.ofSeconds(1).toNanos());
      workerState.put(job.frozen.scopeKey(), "WAITING");
    }
  }

  /** 后台结果尚未由会话线程消费时仍持有槽，避免分析完成与组页启动之间被重复分配。 */
  boolean ownsSlot() {
    return current != null && !current.stale;
  }

  /** 由会话线程推进提交器、后台任务与空闲调度。 */
  void tick(boolean foregroundIdle) throws SQLException, InterruptedException {
    commitAll();
    if (foregroundIdle) {
      if (!idleKnown) {
        idleSince = System.nanoTime();
        idleKnown = true;
      }
    } else {
      idleKnown = false;
      // 交还模型槽后即使后台结果刚好就绪，也不允许它继续组页或发布。
      if (ownsSlot()) preempt();
    }
    advance();
    if (current == null && foregroundIdle) schedule();
    refreshWorkerStates();
  }

  /**
   * 受信适配器的只读状态查询；不制造事实、不触发整理。
   * @param frame {@code op="wiki_status"} 请求
   * @return 受众状态，或名单外统一的 {@code ignored}
   */
  JsonNode status(JsonNode frame) throws SQLException {
    AlphaEvent.validateFields(frame, STATUS_FIELDS);
    String account = AlphaEvent.matching(frame, "account_id", AlphaConfig.ACCOUNT);
    if (!account.equals(config.account()))
      return Json.obj("type", "ignored", "code", "OUT_OF_SCOPE");
    String type = AlphaEvent.text(frame, "chat_type");
    if (!type.equals("group") && !type.equals("private")) throw new AlphaEvent.InvalidInput("chat_type");
    String id = AlphaEvent.matching(frame, "chat_id",
        type.equals("group") ? AlphaConfig.GROUP : AlphaConfig.ACCOUNT);
    if (!config.allows(type, id))
      return Json.obj("type", "ignored", "code", "OUT_OF_SCOPE");
    String conversation = (type.equals("group") ? "group" : "c2c") + ":onebot:" + config.account() + ":" + id;
    String scope = scopeKey(config.character(), stream, conversation);
    Audience audience = audience(scope);
    var pending = pendingChanges(scope);
    ObjectNode result = Json.obj("type", "result", "op", "wiki_status");
    if (audience == null) {
      result.put("state", "ABSENT");
      result.putNull("generation_id");
      result.put("revision", 0);
      result.put("fact_watermark", 0);
    } else {
      result.put("state", audience.state());
      if (audience.activeGeneration() == null) result.putNull("generation_id");
      else result.put("generation_id", audience.activeGeneration());
      result.put("revision", audience.revision());
      result.put("fact_watermark", audience.factWatermark());
    }
    result.put("pending_count", pending.size());
    if (pending.isEmpty()) {
      result.putNull("oldest_pending_ms");
    } else {
      long oldest = pending.stream().mapToLong(change ->
          monotonicArrival(change.scopeKey(), change.eventKey(), change.arrivedAt())).min()
          .orElse(System.nanoTime());
      result.put("oldest_pending_ms", Math.max(0, (System.nanoTime() - oldest) / 1_000_000L));
    }
    result.put("worker_state", workerState.getOrDefault(scope, pending.isEmpty() ? "IDLE" : "WAITING"));
    return result;
  }

  /** 按入站顺序把已确认标签提交为受众序号；队首未就绪或缺标签时停住。 */
  private void commitAll() throws SQLException {
    for (var scope : scopes()) {
      while (true) {
        Inbound head = firstUnconsumed(scope);
        if (head == null || !head.ready()) break;
        String label = head.kind().equals("MESSAGE") ? ledger.classification(head.eventKey()) : "FACT";
        if (label == null || !LABELS.contains(label)) break;
        if (label.equals("QUESTION") || label.equals("TASK")) {
          ledger.update("UPDATE wiki_inbound SET consumed=1 WHERE scope_key=? AND event_key=?",
              scope, head.eventKey());
          continue;
        }
        Audience audience = audience(scope);
        long seq = audience.committedSeq() + 1;
        String kind = head.kind().equals("MESSAGE") ? "SOURCE" : head.kind();
        ledger.transaction(() -> {
          ledger.update("""
              INSERT INTO wiki_change
                (scope_key,seq,event_key,kind,record_id,record_rev,target_id,target_rev,arrived_at,codepoints)
              VALUES (?,?,?,?,?,?,?,?,?,?)
              """, scope, seq, head.eventKey(), kind, head.recordId(), head.recordRev(),
              head.targetId(), head.targetRev(), head.arrivedAt(), head.codepoints());
          ledger.update("UPDATE wiki_audience SET committed_seq=? WHERE scope_key=?", seq, scope);
          ledger.update("UPDATE wiki_inbound SET consumed=1 WHERE scope_key=? AND event_key=?",
              scope, head.eventKey());
        });
      }
    }
  }

  /** 当前没有在途模型调用时推进一个已到期的后台任务。 */
  private void advance() throws SQLException, InterruptedException {
    Job job = current;
    if (job == null) return;
    if (job.stale || job.lease != lease) {
      current = null;
      return;
    }
    if (job.publishing != null) {
      var checkpoint = job.checkpoint;
      if (checkpoint != null) checkpoint.run();
      if (!job.publishing.isDone()) return;
      try {
        var published = job.publishing.get();
        writeManifest(job, published.pages(), published.receipts());
        activate(job, "PUBLISHED");
      } catch (ExecutionException failure) {
        if (failure.getCause() instanceof SQLException sql) throw sql;
        if (failure.getCause() instanceof AlphaSession.Fatal fatal) throw fatal;
        if (failure.getCause() instanceof BuildFailure build) fail(job, build.reason, build.detail);
        else fail(job, "PUBLISH_FAILED", failure.toString());
      } catch (BuildFailure failure) {
        fail(job, failure.reason, failure.detail);
      }
      return;
    }
    if (job.loading != null) {
      if (!job.loading.isDone()) return;
      try {
        acceptMaterials(job, job.loading.get());
      } catch (ExecutionException e) {
        if (e.getCause() instanceof AlphaSession.Fatal fatal) throw fatal;
        if (e.getCause() instanceof BuildFailure failure) fail(job, failure.reason, failure.detail);
        else fail(job, "READ_FAILED", e.toString());
      }
      return;
    }
    if (job.future != null && !job.future.isDone()) return;
    if (job.future != null) {
      String raw;
      try {
        raw = job.future.get();
      } catch (ExecutionException | CancellationException e) {
        if (e.getCause() instanceof AlphaSession.Fatal fatal) throw fatal;
        if (e.getCause() instanceof BuildFailure failure) fail(job, failure.reason, failure.detail);
        else fail(job, e.getCause() instanceof AlphaToolDream.Rejected
            ? "MODEL_REJECTED" : "MODEL_FAILURE", e.toString());
        return;
      }
      job.future = null;
      if (job.phase.equals("analyze")) {
        job.notes = parseNotes(raw);
        if (job.notes == null) {
          fail(job, "ANALYZE_INVALID", raw);
          return;
        }
        job.phase = "organize";
        job.future = submitDream(job,true);
        return;
      }
      if (job.phase.equals("organize")) {
        build(job, raw);
      }
    }
  }

  /** 前台真正空闲时按 32 条 / 600 秒 / 60 秒门槛挑选受众；批次之间轮转。 */
  private void schedule() throws SQLException, InterruptedException {
    long now = System.nanoTime();
    record Ready(String scope, long oldest, String conversation, int count) {}
    var ready = new ArrayList<Ready>();
    for (var scope : scopes()) {
      Audience audience = audience(scope);
      if (audience == null) continue;
      Long retry = retryAfterNanos.get(scope);
      if (retry != null && now < retry) continue;
      var pending = pendingChanges(scope);
      if (pending.isEmpty()) continue;
      long oldest = pending.stream().mapToLong(change ->
          monotonicArrival(change.scopeKey(), change.eventKey(), change.arrivedAt())).min().orElse(now);
      boolean threshold = pending.size() >= BATCH || now - oldest >= OLDEST_TRIGGER;
      boolean idle = idleKnown && System.nanoTime() - idleSince >= IDLE_TRIGGER;
      if (threshold || idle) ready.add(new Ready(scope, oldest, audience.conversation(), pending.size()));
    }
    if (ready.isEmpty()) return;
    ready.sort(Comparator.comparingLong(Ready::oldest).thenComparing(Ready::conversation));
    Ready pick = ready.stream().filter(r -> !r.scope().equals(lastScope)).findFirst().orElse(ready.getFirst());
    start(pick.scope());
  }

  /** 开始一个受众批次：先固定输入与代身份，再判断是否已无可发布事实。 */
  private void start(String scope) throws SQLException, InterruptedException {
    Audience audience = audience(scope);
    if (audience == null) return;
    var pending = pendingChanges(scope);
    if (pending.isEmpty()) return;
    var batch = List.copyOf(pending.subList(0, Math.min(BATCH, pending.size())));
    long through = batch.getLast().seq();
    String generationId = UUID.randomUUID().toString();
    Frozen frozen = new Frozen(scope, generationId, audience.activeGeneration(),
        audience.revision() + 1, through, through, inboundCutoff(scope), Instant.now(), audience.conversation());
    ledger.update("""
        INSERT INTO wiki_generation
          (generation_id,scope_key,base_generation,revision,fact_watermark,through_seq,state,created_at)
        VALUES (?,?,?,?,?,?,?,?)
        """, generationId, scope, audience.activeGeneration(), frozen.revision(), through, through,
        "BUILDING", System.currentTimeMillis());
    Job job = new Job(frozen, lease);
    current = job;
    workerState.put(scope, "BUILDING");
    var liveChanges = liveChanges(scope, through);
    var live = new ArrayList<>(liveChanges.keySet());
    if (live.isEmpty()) {
      publishEmpty(job);
      return;
    }
    // 分类及受众必须在账本线程冻结。工作线程只接触该批副本和只读 Memory。
    var classifications = new HashMap<AlphaEvidence.Ref, Classified>();
    for (var ref : live) classifications.put(ref, classificationFor(liveChanges.get(ref)));
    job.loading = model.submit(() -> loadMaterials(frozen, live, classifications));
  }

  private Materials loadMaterials(Frozen frozen, List<AlphaEvidence.Ref> live,
      Map<AlphaEvidence.Ref, Classified> classifications) throws InterruptedException {
    var items = readRefs(frozen, live);
    if (items == null) throw new BuildFailure("READ_FAILED", "material");
    var text = new LinkedHashMap<AlphaEvidence.Ref, String>();
    var lengths = new HashMap<AlphaEvidence.Ref, Integer>();
    for (var ref : live) {
      var item = items.get(ref);
      if (item == null) continue;
      var classified = classifications.get(ref);
      String value = materialFor(frozen, ref, classified, item);
      text.put(ref, value);
      // 已经读到完整原文时无需重复请求尾窗。
      Integer length = classified != null && "MIXED".equals(classified.label())
          ? codepointLength(frozen, ref, item) : Integer.valueOf(value.codePointCount(0, value.length()));
      if (length != null) lengths.put(ref, length);
    }
    return new Materials(text, lengths);
  }

  /** 只在原租约仍有效时接收读取结果、记账和提交分析。 */
  private void acceptMaterials(Job job, Materials data) throws SQLException, InterruptedException {
    job.loading = null;
    if (data.text().isEmpty()) {
      publishEmpty(job);
      return;
    }
    for (var entry : data.lengths().entrySet()) {
      var ref = entry.getKey();
      ledger.update("""
          UPDATE wiki_change SET codepoints=?
           WHERE scope_key=? AND record_id=? AND record_rev=? AND codepoints IS NULL
          """, entry.getValue(), job.frozen.scopeKey(), ref.id(), ref.revision());
    }
    job.liveRefs = List.copyOf(data.text().keySet());
    job.materials = data.text();
    job.future = submitDream(job, false);
  }

  /** 在唯一写线程准备可见材料，后台模型不访问数据库和发布指针。 */
  private Future<String> submitDream(Job job, boolean organize) throws SQLException, InterruptedException {
    var input=Json.obj("as_of",job.frozen.occurredAt(),"timezone",java.time.ZoneId.systemDefault().getId());
    var sources=input.putArray("batch_sources");
    for (var ref:job.liveRefs) {
      var meta=AlphaToolSources.metadata(ledger,ref);
      if (meta==null) {
        fail(job,"MISSING_SOURCE","无法核验本批原文身份");
        return null;
      }
      sources.add(meta.put("text",job.materials.get(ref)));
    }
    var dream = new AlphaToolDream(job.liveRefs);
    if (!organize) return model.submit(() -> dream.run(model, false, input));

    input.set("notes", job.notes.path("notes"));
    var pages = input.putArray("existing_pages");
    var base = new AlphaQuestionSnapshot(config, ledger, stream)
        .baseline(job.frozen, job.frozen.conversation());
    var approved = Set.copyOf(job.liveRefs);
    var reader = new AlphaQuestionMemory(memory, stream, context(job.frozen), job.frozen.occurredAt(),
        0, config.recallProfile(), null);
    return model.submit(() -> {
      if (base != null) {
        reader.beginRequest();
        var topics = new AlphaQuestionTopics(base, reader, approved);
        try {
          for (var entry : topics.index()) {
            var page = base.files().path(entry.path("name").asText()).path("page");
            boolean valid = page.hasNonNull("facts");
            for (var fact : page.path("facts"))
              valid &= approved.containsAll(AlphaQuestionTopics.references(fact.path("refs")));
            if (valid) pages.add(page);
          }
        } catch (AlphaQuestionMemory.Unavailable e) {
          throw new BuildFailure("READ_FAILED", "existing_pages");
        }
      }
      if (Thread.interrupted()) throw new InterruptedException();
      return dream.run(model, true, input);
    });
  }

  /** 解析分析笔记并进入整理阶段；无效笔记不得自证为来源。 */
  private JsonNode parseNotes(String raw) {
    try {
      JsonNode value = Json.parse(raw);
      if (value == null || !value.isObject() || !value.path("notes").isArray()) return null;
      return value;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /** 从整理结果生成页面、提交候选、双份回读并在事务内切换活动代。 */
  private void build(Job job, String raw) throws SQLException, InterruptedException {
    JsonNode value;
    try {
      value = Json.parse(raw);
    } catch (IllegalArgumentException e) {
      fail(job, "ORGANIZE_INVALID", raw);
      return;
    }
    if (value == null || !value.isObject() || !value.path("pages").isArray()) {
      fail(job, "ORGANIZE_INVALID", raw);
      return;
    }
    List<Page> pages = validPages(value.path("pages"), job.liveRefs);
    if (pages.isEmpty()) {
      fail(job, "NO_PAGES", "仍有有效事实时不得发布空页");
      return;
    }
    job.publishing = model.submit(() -> {
      List<Page> split = splitTopics(pages, job.frozen.revision());
      Map<String, Rendered> rendered = renderTopics(split, job.frozen.revision());
      stage(job, rendered);
      Map<String, AlphaEvidence.Ref> receipts = new LinkedHashMap<>();
      for (var page : rendered.values()) {
        receipts.put(page.name(), candidate(job, page, page.sourceRefs()));
      }
      buildIndexes(job, rendered, receipts);
      readback(job, rendered, receipts);
      return new Publication(rendered, receipts);
    });
  }

  /** 校验模型页名、单行字段、事实引用与链接，丢弃不合契约的页面。 */
  private List<Page> validPages(JsonNode pages, List<AlphaEvidence.Ref> live) {
    var allowed = Set.copyOf(live);
    var names = new java.util.LinkedHashSet<String>();
    var result = new ArrayList<Page>();
    for (var row : pages) {
      String name = row.path("name").asText();
      String title = row.path("title").asText();
      String description = row.path("description").asText();
      if (!name.matches("[a-z][a-z0-9-]{0,63}") || !names.add(name)) continue;
      if (!singleLine(title) || !singleLine(description)) continue;
      var facts = new ArrayList<Fact>();
      for (var rowFact : row.path("facts")) {
        String text = rowFact.path("text").asText();
        if (!singleLine(text)) continue;
        var refs = new ArrayList<AlphaEvidence.Ref>();
        for (var rawRef : rowFact.path("refs")) {
          var ref = ref(rawRef);
          if (ref == null || !allowed.contains(ref) || refs.contains(ref)) continue;
          refs.add(ref);
        }
        if (!refs.isEmpty()) facts.add(new Fact(text, List.copyOf(refs)));
      }
      if (facts.isEmpty()) continue;
      var links = new ArrayList<String>();
      for (var link : row.path("links")) {
        if (link.isTextual() && !links.contains(link.textValue())) links.add(link.textValue());
      }
      result.add(new Page(name, title, description, List.copyOf(facts), List.copyOf(links)));
    }
    if (result.isEmpty()) return List.of();
    var existing = result.stream().map(Page::name).collect(java.util.stream.Collectors.toSet());
    var fixed = new ArrayList<Page>();
    for (var page : result) {
      var links = page.links().stream().filter(existing::contains).filter(name -> !name.equals(page.name())).toList();
      fixed.add(new Page(page.name(), page.title(), page.description(), page.facts(), links));
    }
    return List.copyOf(fixed);
  }

  /** 超限专题按事实顺序拆分；每页仍不超过 16,384 码点和 128 个直接依赖。 */
  private List<Page> splitTopics(List<Page> pages, int revision) throws BuildFailure {
    var splitNames = new LinkedHashMap<String, List<String>>();
    var parts = new ArrayList<Page>();
    for (var page : pages) {
      var pageParts = splitPage(page, revision);
      splitNames.put(page.name(), pageParts.stream().map(Page::name).toList());
      parts.addAll(pageParts);
    }
    var existing = parts.stream().map(Page::name).collect(java.util.stream.Collectors.toSet());
    var result = new ArrayList<Page>();
    for (var page : parts) {
      var links = new ArrayList<String>();
      for (var link : page.links()) {
        var target = splitNames.containsKey(link) ? splitNames.get(link).getFirst() : link;
        if (existing.contains(target) && !target.equals(page.name()) && !links.contains(target))
          links.add(target);
      }
      result.add(new Page(page.name(), page.title(), page.description(), page.facts(), List.copyOf(links)));
    }
    return List.copyOf(result);
  }

  /** 单个专题页仅在超限时按连续事实分组拆分，单条事实无法合法表示时保留失败。 */
  private List<Page> splitPage(Page page, int revision) throws BuildFailure {
    if (fitsTopic(page, page.name(), revision)) return List.of(page);
    var result = new ArrayList<Page>();
    var current = new ArrayList<Fact>();
    int serial = 1;
    for (var fact : page.facts()) {
      current.add(fact);
      var candidate = new Page(page.name() + "-" + serial, page.title(), page.description(),
          List.copyOf(current), page.links());
      if (fitsTopic(candidate, candidate.name(), revision)) continue;
      if (current.size() == 1) throw new BuildFailure("FACT_OVERSIZE", fact.text());
      current.remove(current.size() - 1);
      var part = new Page(page.name() + "-" + serial, page.title(), page.description(),
          List.copyOf(current), page.links());
      if (!fitsTopic(part, part.name(), revision))
        throw new BuildFailure("FACT_OVERSIZE", part.name());
      result.add(part);
      serial++;
      current = new ArrayList<>();
      current.add(fact);
      var single = new Page(page.name() + "-" + serial, page.title(), page.description(),
          List.copyOf(current), page.links());
      if (!fitsTopic(single, single.name(), revision))
        throw new BuildFailure("FACT_OVERSIZE", fact.text());
    }
    if (!current.isEmpty()) {
      var last = new Page(page.name() + "-" + serial, page.title(), page.description(),
          List.copyOf(current), page.links());
      if (!fitsTopic(last, last.name(), revision)) throw new BuildFailure("FACT_OVERSIZE", last.name());
      result.add(last);
    }
    return List.copyOf(result);
  }

  /** 判断单个专题页的渲染结果是否满足页大小与候选直接依赖上限。 */
  private static boolean fitsTopic(Page page, String name, int revision) {
    String markdown = topicMarkdown(page, revision);
    if (markdown.codePointCount(0, markdown.length()) > 16_384) return false;
    var refs = new ArrayList<AlphaEvidence.Ref>();
    for (var fact : page.facts()) for (var ref : fact.refs()) if (!refs.contains(ref)) refs.add(ref);
    return refs.size() <= 128;
  }

  /** 渲染已拆分专题页，保持固定 UTF-8 LF 与单个结尾换行。 */
  private Map<String, Rendered> renderTopics(List<Page> pages, int revision) throws BuildFailure {
    var topics = new ArrayList<Page>(pages);
    topics.sort(Comparator.comparing(Page::name));
    var rendered = new LinkedHashMap<String, Rendered>();
    for (var page : topics) {
      String markdown = topicMarkdown(page, revision);
      int codepoints = markdown.codePointCount(0, markdown.length());
      if (codepoints > 16_384) throw new BuildFailure("PAGE_OVERSIZE", page.name());
      var refs = new ArrayList<AlphaEvidence.Ref>();
      for (var fact : page.facts()) for (var ref : fact.refs()) if (!refs.contains(ref)) refs.add(ref);
      if (refs.size() > 128) throw new BuildFailure("PAGE_REFS", page.name());
      var structured = Json.obj("name", page.name(), "title", page.title(),
          "description", page.description());
      var facts = structured.putArray("facts");
      for (var fact : page.facts()) {
        var row = facts.addObject();
        row.put("text", fact.text());
        var rowRefs = row.putArray("refs");
        for (var ref : fact.refs()) rowRefs.add(ref.json());
      }
      var links = structured.putArray("links");
      for (var link : page.links()) links.add(link);
      rendered.put(page.name(), new Rendered(page.name(), "topic", markdown,
          List.copyOf(refs), structured, page.description()));
    }
    return rendered;
  }

  /** 按 ASCII 子页名顺序分层生成目录：子页先提交，根目录最后提交。 */
  private void buildIndexes(Job job, Map<String, Rendered> rendered,
      Map<String, AlphaEvidence.Ref> receipts) throws SQLException, InterruptedException {
    var level = new ArrayList<IndexItem>();
    for (var page : rendered.values()) {
      level.add(new IndexItem(page.name(), page.description(), page.name(), page.name(),
          receipts.get(page.name())));
    }
    int layer = 1;
    while (!fitsIndex(level)) {
      if (layer > 32) throw new BuildFailure("INDEX_DEPTH", "_index");
      var chunks = packIndex(level);
      var next = new ArrayList<IndexItem>();
      int serial = 1;
      for (var chunk : chunks) {
        String name = "_index-" + layer + "-" + serial++;
        var refs = new ArrayList<AlphaEvidence.Ref>();
        for (var item : chunk) refs.add(item.ref());
        var shard = indexRendered(name, chunk, List.copyOf(refs));
        rendered.put(name, shard);
        stage(job, rendered);
        var ref = candidate(job, shard, shard.sourceRefs());
        receipts.put(name, ref);
        next.add(new IndexItem(name, chunk.getFirst().firstTopic() + ".." + chunk.getLast().lastTopic(),
            chunk.getFirst().firstTopic(), chunk.getLast().lastTopic(), ref));
      }
      level = next;
      layer++;
    }
    var rootRefs = new ArrayList<AlphaEvidence.Ref>();
    for (var item : level) rootRefs.add(item.ref());
    var root = indexRendered("_index", level, List.copyOf(rootRefs));
    rendered.put("_index", root);
    stage(job, rendered);
    receipts.put("_index", candidate(job, root, root.sourceRefs()));
  }

  /** 目录根是否能同时容纳在 128 个直接依赖和 16,384 码点内。 */
  private static boolean fitsIndex(List<IndexItem> items) {
    if (items.size() > 128) return false;
    String markdown = indexMarkdown(items);
    return markdown.codePointCount(0, markdown.length()) <= 16_384;
  }

  /** 把已排序目录项从头装入可容纳的最长连续段，形成下一层分片。 */
  private static List<List<IndexItem>> packIndex(List<IndexItem> items) throws BuildFailure {
    var sorted = new ArrayList<>(items);
    sorted.sort(Comparator.comparing(IndexItem::name));
    var chunks = new ArrayList<List<IndexItem>>();
    var current = new ArrayList<IndexItem>();
    for (var item : sorted) {
      current.add(item);
      if (fitsIndex(current)) continue;
      current.remove(current.size() - 1);
      if (current.isEmpty()) throw new BuildFailure("INDEX_ENTRY_OVERSIZE", item.name());
      chunks.add(List.copyOf(current));
      current = new ArrayList<>();
      current.add(item);
      if (!fitsIndex(current)) throw new BuildFailure("INDEX_ENTRY_OVERSIZE", item.name());
    }
    if (!current.isEmpty()) chunks.add(List.copyOf(current));
    return List.copyOf(chunks);
  }

  /** 构造一个目录分片或根目录页。 */
  private static Rendered indexRendered(String name, List<IndexItem> items,
      List<AlphaEvidence.Ref> refs) {
    String markdown = indexMarkdown(items);
    var page = Json.obj("name", name);
    var entries = page.putArray("entries");
    for (var item : items) entries.add(Json.obj("name", item.name(), "description", item.description()));
    String description = items.isEmpty() ? ""
        : items.getFirst().firstTopic() + ".." + items.getLast().lastTopic();
    return new Rendered(name, "index", markdown, refs, page, description);
  }

  /** 按契约输出 JSON 字符串：短转义处理常用控制符，其余 U+0000–U+001F 用小写四位十六进制。 */
  private static String jsonString(String value) {
    var text = new StringBuilder("\"");
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      switch (c) {
        case '\"' -> text.append("\\\"");
        case '\\' -> text.append("\\\\");
        case '\b' -> text.append("\\b");
        case '\f' -> text.append("\\f");
        case '\n' -> text.append("\\n");
        case '\r' -> text.append("\\r");
        case '\t' -> text.append("\\t");
        default -> {
          if (c < 0x20) text.append(String.format("\\u%04x", (int) c));
          else text.append(c);
        }
      }
    }
    return text.append('\"').toString();
  }

  /** 按共享契约生成专题 Markdown 字节内容。 */
  private static String topicMarkdown(Page page, int revision) {
    var refs = new ArrayList<AlphaEvidence.Ref>();
    for (var fact : page.facts()) for (var ref : fact.refs()) if (!refs.contains(ref)) refs.add(ref);
    var text = new StringBuilder();
    text.append("---\n");
    text.append("name: ").append(page.name()).append('\n');
    text.append("description: ").append(jsonString(page.description())).append('\n');
    text.append("metadata: {revision: ").append(revision).append("}\n");
    text.append("---\n\n");
    text.append("# ").append(page.title()).append("\n\n");
    for (var fact : page.facts()) {
      text.append("- ").append(fact.text()).append(" 〔");
      var labels = new ArrayList<String>();
      for (var ref : fact.refs()) labels.add("S" + (refs.indexOf(ref) + 1));
      text.append(String.join(", ", labels)).append("〕\n");
    }
    if (!page.links().isEmpty()) {
      text.append("\n相关专题　");
      var links = new ArrayList<String>();
      for (var link : page.links()) links.add("[[" + link + "]]");
      text.append(String.join(" · ", links)).append('\n');
    }
    text.append("\n## 出处\n\n");
    for (int i = 0; i < refs.size(); i++) {
      text.append("- S").append(i + 1).append('　')
          .append(refs.get(i).id()).append('@').append(refs.get(i).revision()).append('\n');
    }
    return text.toString();
  }

  /** 生成目录页 Markdown，仅列本代现存子页或下一层分片。 */
  private static String indexMarkdown(List<IndexItem> items) {
    var text = new StringBuilder("# 专题索引\n\n");
    for (var item : items) {
      text.append("- [[").append(item.name()).append("]]　")
          .append(item.description()).append('\n');
    }
    return text.toString();
  }

  /** 先把本代身份、页面与草稿清单落盘，再开始发出候选请求。 */
  private void stage(Job job, Map<String, Rendered> pages) throws SQLException, InterruptedException {
    try {
      java.nio.file.Path dir = generationDir(job.frozen);
      java.nio.file.Files.createDirectories(dir);
      for (var page : pages.values()) {
        if (Thread.interrupted()) throw new InterruptedException();
        writeAtomic(dir.resolve(page.name() + ".md"),
            page.markdown().getBytes(StandardCharsets.UTF_8));
      }
      var draft = manifest(job.frozen, pages, Map.of());
      writeAtomic(dir.resolve("manifest.json"), Json.str(draft).getBytes(StandardCharsets.UTF_8));
    } catch (java.io.IOException e) {
      throw new BuildFailure("STAGE_IO", e.toString());
    }
    job.onWriter(() -> {
      ledger.update("UPDATE wiki_generation SET state='STAGED' WHERE generation_id=?",
          job.frozen.generationId());
      return null;
    });
  }

  /** 提交单页候选；响应丢失时先按同键查回执，409 直接废弃本代。 */
  private AlphaEvidence.Ref candidate(Job job, Rendered page, List<AlphaEvidence.Ref> refs)
      throws SQLException, InterruptedException {
    var existing = job.onWriter(() -> receipt(job.frozen.scopeKey(), job.frozen.generationId(), page.name()));
    if (existing != null) return existing;
    return postCandidate(job, page, refs);
  }

  /** 以稳定事件键提交候选；仅在本代内容、依赖与键完全相同时重试同一请求。 */
  private AlphaEvidence.Ref postCandidate(Job job, Rendered page, List<AlphaEvidence.Ref> refs)
      throws SQLException, InterruptedException {
    String eventId = "wiki:" + job.frozen.scopeKey() + ":" + job.frozen.generationId() + ":" + page.name();
    var body = Json.obj("context", context(job.frozen), "source_instance", config.source(),
        "event_id", eventId, "kind", "summary", "author", "MASTER", "topic", page.name(),
        "content", page.markdown(), "occurred_at", job.frozen.occurredAt().toString());
    var sourceRefs = body.putArray("source_refs");
    for (var ref : refs) sourceRefs.add(ref.json());
    for (int attempt = 0; attempt < 2; attempt++) {
      if (Thread.interrupted()) throw new InterruptedException();
      var response = memory.candidates(body);
      if (response.status() == 200 && AlphaMemory.durable(response.body())) {
        return job.onWriter(() -> persistReceipt(job, page.name(), eventId, response.body()));
      }
      if (response.status() == 409) {
        throw new BuildFailure("CONFLICT", eventId);
      }
      if (response.status() == 0 || response.status() >= 500) {
        var lookup = memory.lookup(eventId);
        if (lookup.status() == 200 && AlphaMemory.durable(lookup.body()))
          return job.onWriter(() -> persistReceipt(job, page.name(), eventId, lookup.body()));
        String code = lookup.body().path("code").asText();
        if (lookup.status() == 404 || code.equals("NOT_FOUND")) continue;
        throw new BuildFailure("RECEIPT_LOOKUP", eventId);
      }
      throw new BuildFailure("CANDIDATE_REJECTED", eventId + ":" + response.status());
    }
    throw new BuildFailure("CANDIDATE_LOST", eventId);
  }

  /** 保存候选回执，供响应丢失与重启复用同一事件键。 */
  private AlphaEvidence.Ref persistReceipt(Job job, String page, String eventId, JsonNode body)
      throws SQLException {
    String record = body.path("record_id").asText();
    long revision = body.path("revision").asLong();
    if (!AlphaControl.RECORD_ID.matcher(record).matches() || revision < 1)
      throw new BuildFailure("RECEIPT_INVALID", eventId);
    ledger.update("""
        INSERT OR REPLACE INTO wiki_receipt
          (scope_key,generation_id,page,event_id,record_id,revision,seq)
        VALUES (?,?,?,?,?,?,?)
        """, job.frozen.scopeKey(), job.frozen.generationId(), page, eventId, record, revision,
        body.path("seq").asLong());
    return new AlphaEvidence.Ref(record, revision);
  }

  /** 按清单明确修订分批回读 Memory 副本，逐页比较本地字节、哈希与码点数。 */
  private void readback(Job job, Map<String, Rendered> pages,
      Map<String, AlphaEvidence.Ref> receipts) throws SQLException, InterruptedException {
    var ordered = new ArrayList<Map.Entry<Rendered, AlphaEvidence.Ref>>();
    for (var page : pages.values()) {
      var ref = receipts.get(page.name());
      if (ref == null) throw new BuildFailure("READBACK_MISSING", page.name());
      ordered.add(Map.entry(page, ref));
    }
    for (int start = 0; start < ordered.size(); start += 128) {
      var chunk = ordered.subList(start, Math.min(start + 128, ordered.size()));
      var targets = Json.M.createArrayNode();
      for (var entry : chunk) targets.add(entry.getValue().json());
      var body = Json.obj("context", context(job.frozen), "targets", targets,
          "kind", "HISTORY", "use", "CITE", "as_of_valid", job.frozen.occurredAt().toString(),
          "start", 0, "length", 16_384);
      var response = memory.read(body);
      if (response.status() != 200) throw new BuildFailure("READBACK_FAILED", "batch");
      var items = new HashMap<AlphaEvidence.Ref, JsonNode>();
      for (var row : response.body().path("items")) {
        var got = ref(row.path("ref"));
        if (got != null) items.put(got, row);
      }
      for (var entry : chunk) {
        var page = entry.getKey();
        var ref = entry.getValue();
        JsonNode item = items.get(ref);
        if (item == null || !item.path("status").asText().equals("ONLINE"))
          throw new BuildFailure("READBACK_MISSING", page.name());
        String text = item.path("text").asText(null);
        if (text == null || !text.equals(page.markdown()))
          throw new BuildFailure("READBACK_CONTENT", page.name());
        byte[] local = page.markdown().getBytes(StandardCharsets.UTF_8);
        byte[] remote = text.getBytes(StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(local, remote)
            || !Json.hash(local).equals(Json.hash(remote))
            || page.markdown().codePointCount(0, page.markdown().length())
                != text.codePointCount(0, text.length()))
          throw new BuildFailure("READBACK_HASH", page.name());
      }
    }
  }

  /** 双份回读通过后写最终清单并持久化 VERIFIED。 */
  private void writeManifest(Job job, Map<String, Rendered> pages,
      Map<String, AlphaEvidence.Ref> receipts) throws SQLException {
    try {
      var manifest = manifest(job.frozen, pages, receipts);
      byte[] bytes = Json.str(manifest).getBytes(StandardCharsets.UTF_8);
      writeAtomic(generationDir(job.frozen).resolve("manifest.json"), bytes);
      ledger.update("UPDATE wiki_generation SET state='VERIFIED', manifest_sha256=? WHERE generation_id=?",
          Json.hash(bytes), job.frozen.generationId());
    } catch (java.io.IOException e) {
      throw new BuildFailure("MANIFEST_IO", e.toString());
    }
  }

  /** 构造清单，files 以页名为键并记录精确 ref、哈希与码点数。 */
  private ObjectNode manifest(Frozen frozen, Map<String, Rendered> pages,
      Map<String, AlphaEvidence.Ref> receipts) {
    var audience = Json.obj("character_id", config.character(), "stream_id", stream,
        "conversation_id", frozen.conversation());
    var manifest = Json.obj("format_version", 1, "audience", audience,
        "generation_id", frozen.generationId(), "base_generation_id", frozen.baseGeneration(),
        "revision", frozen.revision(), "fact_watermark", frozen.factWatermark());
    var files = manifest.putObject("files");
    for (var page : pages.values()) {
      var meta = files.putObject(page.name());
      meta.put("kind", page.kind());
      if (receipts.containsKey(page.name())) meta.set("ref", receipts.get(page.name()).json());
      byte[] bytes = page.markdown().getBytes(StandardCharsets.UTF_8);
      meta.put("sha256", Json.hash(bytes));
      meta.put("codepoints", page.markdown().codePointCount(0, page.markdown().length()));
      var refs = meta.putArray("source_refs");
      for (var ref : page.sourceRefs()) refs.add(ref.json());
      meta.set("page", page.page());
    }
    return manifest;
  }

  /** 在单事务内比对基准、推进水位、切换活动代并标记已消费变更。 */
  private void activate(Job job, String state) throws SQLException {
    Frozen frozen = job.frozen;
    try {
      ledger.transaction(() -> {
        Audience now = audience(frozen.scopeKey());
        if (!java.util.Objects.equals(now == null ? null : now.activeGeneration(), frozen.baseGeneration())
            || now == null || now.revision() != frozen.revision() - 1)
          throw new BuildFailure("BASE_ADVANCED", frozen.generationId());
        ledger.update("""
            UPDATE wiki_audience SET active_generation=?, fact_watermark=?, revision=?, state=?
             WHERE scope_key=?
            """, frozen.generationId(), frozen.factWatermark(), frozen.revision(), state,
            frozen.scopeKey());
        ledger.update("""
            UPDATE wiki_change SET consumed_gen=?
             WHERE scope_key=? AND seq<=? AND consumed_gen IS NULL
            """, frozen.generationId(), frozen.scopeKey(), frozen.throughSeq());
        ledger.update("DELETE FROM wiki_retry WHERE scope_key=?", frozen.scopeKey());
        ledger.update("UPDATE wiki_generation SET state='ACTIVE' WHERE generation_id=?",
            frozen.generationId());
      });
    } catch (BuildFailure failure) {
      fail(job, failure.reason, failure.detail);
      return;
    } catch (SQLException e) {
      fail(job, "ACTIVATE_FAILED", e.toString());
      return;
    }
    current = null;
    lastScope = frozen.scopeKey();
    failures.remove(frozen.scopeKey());
    retryAfterNanos.remove(frozen.scopeKey());
    workerState.put(frozen.scopeKey(),
        pendingChanges(frozen.scopeKey()).isEmpty() ? "IDLE" : "WAITING");
  }

  /** 本批与可继承旧事实都无可发布内容时发布 EMPTY，不提交任何候选。 */
  private void publishEmpty(Job job) throws SQLException {
    Frozen frozen = job.frozen;
    try {
      ledger.transaction(() -> {
        Audience now = audience(frozen.scopeKey());
        if (now == null
            || !java.util.Objects.equals(now.activeGeneration(), frozen.baseGeneration())
            || now.revision() != frozen.revision() - 1)
          throw new BuildFailure("BASE_ADVANCED", frozen.generationId());
        ledger.update("""
            UPDATE wiki_audience SET active_generation=?, fact_watermark=?, revision=?, state='EMPTY'
             WHERE scope_key=?
            """, frozen.generationId(), frozen.factWatermark(), frozen.revision(), frozen.scopeKey());
        ledger.update("""
            UPDATE wiki_change SET consumed_gen=?
             WHERE scope_key=? AND seq<=? AND consumed_gen IS NULL
            """, frozen.generationId(), frozen.scopeKey(), frozen.throughSeq());
        ledger.update("DELETE FROM wiki_retry WHERE scope_key=?", frozen.scopeKey());
        ledger.update("UPDATE wiki_generation SET state='ACTIVE' WHERE generation_id=?",
            frozen.generationId());
      });
    } catch (BuildFailure failure) {
      fail(job, failure.reason, failure.detail);
      return;
    } catch (SQLException e) {
      fail(job, "ACTIVATE_FAILED", e.toString());
      return;
    }
    current = null;
    lastScope = frozen.scopeKey();
    failures.remove(frozen.scopeKey());
    retryAfterNanos.remove(frozen.scopeKey());
    workerState.put(frozen.scopeKey(), "IDLE");
  }

  /** 记录拒绝原因、废弃本代并执行有界退避，待办保持原样。 */
  private void fail(Job job, String reason, String detail) throws SQLException {
    Frozen frozen = job == null ? null : job.frozen;
    if (frozen != null) {
      String scope = frozen.scopeKey();
      int count = Math.min(3, failures.getOrDefault(scope, 0) + 1);
      long now = System.currentTimeMillis();
      Long deadline = count == 3 ? null : "MODEL_REJECTED".equals(reason)
          ? Long.MAX_VALUE : now + (count == 1 ? 30_000L : 120_000L);
      // 失败代、拒绝原因和下一次资格一起落盘，避免崩溃后丢掉退避或重复扣次。
      ledger.transaction(() -> {
        ledger.update("UPDATE wiki_generation SET state='ABANDONED', detail=? WHERE generation_id=?",
            detail, frozen.generationId());
        ledger.update("INSERT INTO wiki_reject VALUES (?,?,?,?,?)",
            scope, frozen.generationId(), reason, detail, now);
        ledger.update("""
            INSERT INTO wiki_retry(scope_key,failures,retry_at_ms) VALUES (?,?,?)
            ON CONFLICT(scope_key) DO UPDATE SET failures=excluded.failures,retry_at_ms=excluded.retry_at_ms
            """, scope, count, deadline);
      });
      restoreRetry(scope, count, deadline);
      System.err.println(Json.str(Json.obj("level", "WARN", "code", "WIKI_REJECT",
          "reason", reason, "generation_id", frozen.generationId(), "scope_key", scope,
          "failures", count, "retry_at_ms", deadline)));
    }
    current = null;
  }

  /**
   * 将剩余退避期换算为进程内单调时钟，重启前已经等待的时间计入期限。
   * @param scope 目标受众
   * @param count 连续失败次数
   * @param deadline 下次可执行的时间戳，空值表示已停止自动重试
   */
  private void restoreRetry(String scope, int count, Long deadline) {
    failures.put(scope, count);
    // 兼容旧库对第三次失败才允许空值的约束，明确拒绝用最大值表示无下一次尝试。
    boolean stopped = deadline == null || deadline == Long.MAX_VALUE;
    long remaining = stopped ? 0 : Math.max(0, deadline - System.currentTimeMillis());
    retryAfterNanos.put(scope, stopped ? Long.MAX_VALUE :
        System.nanoTime() + Duration.ofMillis(remaining).toNanos());
    workerState.put(scope, remaining > 0 ? "BACKOFF" : "WAITING");
  }

  /** 计算批次可引用的最新来源：同记录后到的修订或撤权覆盖先前来源。 */
  private Map<AlphaEvidence.Ref, Change> liveChanges(String scope, long through) throws SQLException {
    var latest = new LinkedHashMap<String, Change>();
    try (var statement = ledger.connection().prepareStatement("""
        SELECT * FROM wiki_change WHERE scope_key=? AND seq<=? ORDER BY seq
        """)) {
      statement.setString(1, scope);
      statement.setLong(2, through);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          Change change = readChange(rows);
          latest.put(change.recordId(), change);
        }
      }
    }
    var result = new LinkedHashMap<AlphaEvidence.Ref, Change>();
    for (var change : latest.values()) {
      if (change.kind().equals("SOURCE"))
        result.put(new AlphaEvidence.Ref(change.recordId(), change.recordRev()), change);
    }
    return result;
  }

  /** 按精确 ref 读取本批材料，只接受当前受众可 CITE 的 ONLINE 项。 */
  private Map<AlphaEvidence.Ref, JsonNode> readRefs(Frozen frozen, List<AlphaEvidence.Ref> refs)
      throws InterruptedException {
    String conversation = frozen.conversation();
    var result = new HashMap<AlphaEvidence.Ref, JsonNode>();
    // 每批最多 128 个显式 ref；长原文先按 0..16383 的窗口读取，尾窗另行确认。
    for (int start = 0; start < refs.size(); start += 128) {
      var chunk = refs.subList(start, Math.min(start + 128, refs.size()));
      var targets = Json.M.createArrayNode();
      for (var ref : chunk) targets.add(ref.json());
      var body = Json.obj("context", context(frozen), "targets", targets, "kind", "HISTORY",
          "use", "CITE", "as_of_valid", frozen.occurredAt().toString(), "start", 0, "length", 16_384);
      var response = memory.read(body);
      if (response.status() != 200) return null;
      JsonNode value = response.body();
      String actual = value.path("stream_id").asText();
      if (!actual.isEmpty() && !actual.equals(stream))
        throw new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", "stream_id");
      if (!value.path("items").isArray()) return null;
      for (var item : value.path("items")) {
        if (!item.path("status").asText().equals("ONLINE")) continue;
        var ref = ref(item.path("ref"));
        if (ref == null || !chunk.contains(ref)) continue;
        if (!conversation.equals(item.path("citation_scope").asText())) continue;
        result.put(ref, item);
      }
    }
    return result;
  }

  /**
   * 读取长原文的确认长度；只有同一精确 ref、ONLINE 且当前受众可 CITE 的尾窗才能结束计算。
   * 任何其他响应都返回 {@code null}，表示长度未知，调用方不得写入 codepoints。
   */
  private Integer codepointLength(Frozen frozen, AlphaEvidence.Ref ref, JsonNode item)
      throws InterruptedException {
    String text = item.path("text").asText("");
    int first = text.codePointCount(0, text.length());
    if (first < 16_384) return first;
    String conversation = frozen.conversation();
    int total = first;
    for (int start = 16_384; start < 16_384 * 1024; start += 16_384) {
      var body = Json.obj("context", context(frozen), "targets", List.of(ref.json()),
          "kind", "HISTORY", "use", "CITE", "as_of_valid", frozen.occurredAt().toString(),
          "start", start, "length", 16_384);
      var response = memory.read(body);
      if (response.status() != 200) return null;
      JsonNode value = response.body();
      if (!value.path("items").isArray()) return null;
      JsonNode tail = null;
      for (var row : value.path("items")) {
        if (ref.equals(ref(row.path("ref")))) tail = row;
      }
      if (tail == null || !tail.path("status").asText().equals("ONLINE")
          || !conversation.equals(tail.path("citation_scope").asText())) return null;
      int count = tail.path("text").asText("").codePointCount(
          0, tail.path("text").asText("").length());
      total += count;
      if (count < 16_384) return total;
    }
    return null;
  }

  /** 构造冻结受众的 MASTER 上下文。 */
  private ObjectNode context(Frozen frozen) {
    String conversation = frozen.conversation();
    return Json.obj("character_id", config.character(), "conversation_id", conversation,
        "session_id", conversation, "role", "MASTER", "actor_id", config.account());
  }

  /** 读取 MIXED 归类保存的码点区间。 */
  private List<int[]> spans(String eventKey) throws SQLException {
    try (var statement = ledger.connection().prepareStatement("""
        SELECT fact_spans FROM alpha_classification WHERE event_id=?
        """)) {
      statement.setString(1, eventKey);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) return List.of();
        var result = new ArrayList<int[]>();
        for (var pair : Json.parse(rows.getString(1))) {
          if (pair.isArray() && pair.size() == 2
              && pair.get(0).isIntegralNumber() && pair.get(1).isIntegralNumber())
            result.add(new int[]{pair.get(0).intValue(), pair.get(1).intValue()});
        }
        return List.copyOf(result);
      }
    }
  }

  /** MIXED 仅暴露事实片段，缺失分类时沿用完整原文读取路径。 */
  private String materialFor(Frozen frozen, AlphaEvidence.Ref ref, Classified classified, JsonNode item)
      throws InterruptedException {
    if (classified != null && "MIXED".equals(classified.label())) {
      if (classified.spans().isEmpty())
        throw new BuildFailure("MIXED_SPANS_MISSING", ref.id());
      var parts = new ArrayList<String>();
      for (var span : classified.spans()) {
        if (span[1] <= span[0]) continue;
        parts.add(readSpan(frozen, ref, span[0], span[1]));
      }
      if (parts.isEmpty()) throw new BuildFailure("MIXED_SPANS_MISSING", ref.id());
      return String.join("\n", parts);
    }
    return fullText(frozen, ref, item);
  }

  /** 一条已持久归类及其 MIXED 区间。 */
  private record Classified(String label, List<int[]> spans) {}

  /** 解析当前记录修订的持久归类；跨会话授权时可回查同一记录的消息事件。 */
  private Classified classificationFor(Change change) throws SQLException {
    String label = ledger.classification(change.eventKey());
    String eventKey = change.eventKey();
    if (label == null) {
      eventKey = classifiedEvent(change.recordId(), change.recordRev());
      if (eventKey != null) label = ledger.classification(eventKey);
    }
    if (label == null) return null;
    return new Classified(label, "MIXED".equals(label) && eventKey != null
        ? spans(eventKey) : List.of());
  }

  /** 在账本消息中查找同一精确记录修订的稳定事件键。 */
  private String classifiedEvent(String recordId, long revision) throws SQLException {
    try (var statement = ledger.connection().createStatement();
         var rows = statement.executeQuery("""
             SELECT event_id,details FROM events WHERE event_id LIKE 'msg:%'
             """)) {
      while (rows.next()) {
        JsonNode details = Json.parse(rows.getString(2));
        if (recordId.equals(details.path("record_id").asText())
            && revision == details.path("revision").asLong())
          return rows.getString(1);
      }
    }
    return null;
  }

  /** 按 Memory Reader 上限把单个 MIXED 事实区间切成连续窗口并逐窗校验码点数。 */
  private String readSpan(Frozen frozen, AlphaEvidence.Ref ref, int start, int end)
      throws InterruptedException {
    var text = new StringBuilder();
    for (int cursor = start; cursor < end; ) {
      int length = Math.min(16_384, end - cursor);
      String chunk = readWindow(frozen, ref, cursor, length);
      int got = chunk.codePointCount(0, chunk.length());
      if (got != length)
        throw new BuildFailure("MIXED_SHORT_READ",
            "start=" + cursor + " expected=" + length + " got=" + got);
      text.append(chunk);
      cursor += length;
    }
    return text.toString();
  }

  /** 读取完整原文；首窗恰好填满时继续按窗口读取，绝不把截断当完整材料。 */
  private String fullText(Frozen frozen, AlphaEvidence.Ref ref, JsonNode item)
      throws InterruptedException {
    String first = item.path("text").asText("");
    if (first.codePointCount(0, first.length()) < 16_384) return first;
    var text = new StringBuilder(first);
    for (int start = 16_384; start < 16_384 * 1024; start += 16_384) {
      String chunk = readWindow(frozen, ref, start, 16_384);
      text.append(chunk);
      if (chunk.codePointCount(0, chunk.length()) < 16_384) return text.toString();
    }
    throw new BuildFailure("MATERIAL_OVERSIZE", ref.id());
  }

  /** 以显式 start/length 读取同一精确 ref 的可引用窗口。 */
  private String readWindow(Frozen frozen, AlphaEvidence.Ref ref, int start, int length)
      throws InterruptedException {
    if (length < 1 || length > 16_384)
      throw new BuildFailure("WINDOW_SIZE", "start=" + start + " length=" + length);
    var body = Json.obj("context", context(frozen), "targets", List.of(ref.json()),
        "kind", "HISTORY", "use", "CITE", "as_of_valid", frozen.occurredAt().toString(),
        "start", start, "length", length);
    var response = memory.read(body);
    if (response.status() != 200) throw new BuildFailure("MATERIAL_READ", ref.id());
    JsonNode value = response.body();
    if (!value.path("items").isArray()) throw new BuildFailure("MATERIAL_READ", ref.id());
    String conversation = frozen.conversation();
    for (var row : value.path("items")) {
      var got = ref(row.path("ref"));
      if (ref.equals(got) && row.path("status").asText().equals("ONLINE")
          && conversation.equals(row.path("citation_scope").asText()))
        return row.path("text").asText("");
    }
    throw new BuildFailure("MATERIAL_READ", ref.id());
  }

  /** 提交前已消费的入站上界，用于冻结边界。 */
  private long inboundCutoff(String scope) throws SQLException {
    try (var statement = ledger.connection().prepareStatement("""
        SELECT MAX(inbound_seq) FROM wiki_inbound WHERE scope_key=? AND consumed=1
        """)) {
      statement.setString(1, scope);
      try (var rows = statement.executeQuery()) {
        long value = rows.next() ? rows.getLong(1) : 0;
        return rows.wasNull() ? 0 : value;
      }
    }
  }

  /** 读取已持久化的页面回执，不存在时返回空值。 */
  private AlphaEvidence.Ref receipt(String scope, String generation, String page) throws SQLException {
    try (var statement = ledger.connection().prepareStatement("""
        SELECT record_id,revision FROM wiki_receipt
         WHERE scope_key=? AND generation_id=? AND page=?
        """)) {
      statement.setString(1, scope);
      statement.setString(2, generation);
      statement.setString(3, page);
      try (var rows = statement.executeQuery()) {
        return rows.next()
            ? new AlphaEvidence.Ref(rows.getString(1), rows.getLong(2)) : null;
      }
    }
  }

  /** 按页名生成暂存目录。 */
  private java.nio.file.Path generationDir(Frozen frozen) {
    return config.directory().resolve("wiki").resolve(frozen.scopeKey()).resolve(frozen.generationId());
  }

  /** 先写临时文件再原子改名，避免半成品进入清单。 */
  private static void writeAtomic(java.nio.file.Path path, byte[] bytes) throws java.io.IOException {
    java.nio.file.Files.createDirectories(path.getParent());
    var temp = path.resolveSibling(path.getFileName() + ".tmp-" + UUID.randomUUID());
    java.nio.file.Files.write(temp, bytes);
    try {
      java.nio.file.Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
          java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    } catch (java.nio.file.AtomicMoveNotSupportedException e) {
      java.nio.file.Files.move(temp, path, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** 校验页名字段与引用结构。 */
  private static AlphaEvidence.Ref ref(JsonNode node) {
    String id = node.path("record_id").asText();
    long revision = node.path("revision").asLong();
    if (!AlphaControl.RECORD_ID.matcher(id).matches() || revision < 1) return null;
    return new AlphaEvidence.Ref(id, revision);
  }

  /** 返回原文 Unicode 码点数。 */
  private static Integer codePoints(String text) {
    return text == null || text.isEmpty() ? null : text.codePointCount(0, text.length());
  }

  /** 页面字段必须是单行非空白字符串。 */
  private static boolean singleLine(String value) {
    return value != null && !value.isBlank() && value.indexOf('\n') < 0 && value.indexOf('\r') < 0;
  }

  /** 刷新每个受众的可观察 worker_state。 */
  private void refreshWorkerStates() throws SQLException {
    long now = System.nanoTime();
    for (var scope : scopes()) {
      if (current != null && current.frozen.scopeKey().equals(scope)) {
        workerState.put(scope, current.phase.equals("organize") ? "VERIFYING" : "BUILDING");
        continue;
      }
      Long retry = retryAfterNanos.get(scope);
      if (retry != null && now < retry) {
        workerState.put(scope, retry == Long.MAX_VALUE ? "WAITING" : "BACKOFF");
        continue;
      }
      workerState.put(scope, pendingChanges(scope).isEmpty() ? "IDLE" : "WAITING");
    }
  }

  /** 本代构建被拒绝的原因。 */
  private static final class BuildFailure extends RuntimeException {
    @java.io.Serial private static final long serialVersionUID = 1L;
    final String reason;
    final String detail;

    BuildFailure(String reason, String detail) {
      super(reason);
      this.reason = reason;
      this.detail = detail;
    }
  }

  /**
   * 启动时仅用本地账本补齐入站与受众登记，不重发 Memory；入站顺序以首次接受为准。
   */
  void recover() throws SQLException, InterruptedException {
    record Persisted(String key, String path, String request, String state, String details,
        String received) {}
    var persisted = new ArrayList<Persisted>();
    try (var statement = ledger.connection().createStatement();
         var rows = statement.executeQuery("""
             SELECT event_id,path,request,state,details,first_received_at FROM events ORDER BY rowid
             """)) {
      while (rows.next()) {
        persisted.add(new Persisted(rows.getString(1), rows.getString(2), rows.getString(3),
            rows.getString(4), rows.getString(5), rows.getString(6)));
      }
    }
    for (var event : persisted) {
      try {
        ledger.recordInbound(event.key(), Instant.parse(event.received()));
      } catch (java.time.format.DateTimeParseException ignored) {
        ledger.recordInbound(event.key(), Instant.EPOCH);
      }
    }
    for (var event : persisted) {
      if ("REFUSED".equals(event.state()) || "CONFLICT".equals(event.state())) continue;
      Long inbound = ledger.inboundSeq(event.key());
      if (inbound == null) continue;
      JsonNode request;
      try {
        request = Json.parse(event.request());
      } catch (IllegalArgumentException e) {
        continue;
      }
      JsonNode details = Json.parse(event.details());
      String conversation = request.path("context").path("conversation_id").asText();
      String path = event.path();
      long arrived = arrived(event.received());
      boolean durable = "DURABLE".equals(event.state());
      if (path.equals(AlphaLedger.INGEST)) {
        if (conversation.isBlank() || !config.allowsConversation(conversation)) continue;
        String scope = ensureAudience(conversation);
        Integer codepoints = codePoints(request.path("content").asText(""));
        ledger.update("""
            INSERT OR IGNORE INTO wiki_inbound
              (scope_key,event_key,inbound_seq,kind,arrived_at,codepoints,ready,consumed)
            VALUES (?,?,?,?,?,?,?,0)
            """, scope, event.key(), inbound, "MESSAGE", arrived, codepoints,
            ready(details) ? 1 : 0);
        if (ready(details)) fillMessage(scope, event.key(), details);
        continue;
      }
      if (path.equals(AlphaControl.CORRECTIONS)) {
        if (conversation.isBlank() || !config.allowsConversation(conversation)) continue;
        String scope = ensureAudience(conversation);
        String kind = "RETRACT".equals(request.path("operation").asText()) ? "INVALIDATION" : "SOURCE";
        Integer codepoints = kind.equals("INVALIDATION") ? null
            : codePoints(request.path("content").asText(""));
        ledger.update("""
            INSERT OR IGNORE INTO wiki_inbound
              (scope_key,event_key,inbound_seq,kind,arrived_at,codepoints,ready,consumed)
            VALUES (?,?,?,?,?,?,?,0)
            """, scope, event.key(), inbound, kind, arrived, codepoints, ready(details) ? 1 : 0);
        if (ready(details)) fillCorrection(scope, event.key(), kind, details);
        continue;
      }
      String revoked = revokedGrant(path);
      if (revoked != null) {
        var grant = grant(revoked);
        if (grant == null) continue;
        if (durable) {
          ledger.transaction(() -> confirmRevoke(event.key(), revoked, grant));
        } else {
          ledger.update("""
              INSERT OR IGNORE INTO wiki_inbound
                (scope_key,event_key,inbound_seq,kind,arrived_at,ready,consumed)
              VALUES (?,?,?,'INVALIDATION',?,0,0)
              """, grant.scope(), event.key(), inbound, arrived);
        }
        continue;
      }
      if (path.equals(AlphaControl.GRANTS)) {
        String target = request.path("target_conversation_id").asText();
        if (target.isBlank() || !config.allowsConversation(target)) continue;
        String scope = ensureAudience(target);
        String record = request.path("source_ref").path("record_id").asText();
        long revision = request.path("source_ref").path("revision").asLong();
        ledger.update("""
            INSERT OR IGNORE INTO wiki_inbound
              (scope_key,event_key,inbound_seq,kind,arrived_at,codepoints,ready,consumed)
            VALUES (?,?,?,?,?,?,?,0)
            """, scope, event.key(), inbound, "SOURCE", arrived, null, durable ? 1 : 0);
        if (durable) {
          ledger.update("""
              UPDATE wiki_inbound SET record_id=?,record_rev=?,ready=1
               WHERE scope_key=? AND event_key=?
              """, record, revision, scope, event.key());
          String grantId = details.path("grant_id").asText();
          if (!grantId.isBlank())
            ledger.update("INSERT OR REPLACE INTO wiki_grant VALUES (?,?,?,?)",
                grantId, scope, record, revision);
        }
      }
    }
    // 首个 wiki_status 可以在第一次调度前到达，因此必须在 ready 前恢复。
    try (var sql = ledger.connection().createStatement();
         var rows = sql.executeQuery("SELECT scope_key,failures,retry_at_ms FROM wiki_retry")) {
      while (rows.next()) {
        long at = rows.getLong(3);
        Long deadline = rows.wasNull() ? null : at;
        restoreRetry(rows.getString(1), rows.getInt(2), deadline);
      }
    }
    resumeGenerations();
  }

  /** 重启时按原 generation_id 恢复已完整落盘但尚未切换指针的候选代。 */
  private void resumeGenerations() throws SQLException, InterruptedException {
    record GenerationRow(String scope, String generation, String base, int revision,
        long through, long createdAt) {}
    var rows = new ArrayList<GenerationRow>();
    try (var statement = ledger.connection().createStatement();
         var results = statement.executeQuery("""
             SELECT * FROM wiki_generation
              WHERE state IN ('BUILDING','STAGED','VERIFIED') ORDER BY created_at
             """)) {
      while (results.next()) {
        rows.add(new GenerationRow(results.getString("scope_key"),
            results.getString("generation_id"), results.getString("base_generation"),
            results.getInt("revision"), results.getLong("through_seq"), results.getLong("created_at")));
      }
    }
    for (var row : rows) resume(row.scope(), row.generation(), row.base(), row.revision(),
        row.through(), row.createdAt());
  }

  /** 重核本地文件、原始事件键回执、基准与来源后提交一次同一代的指针切换。 */
  private void resume(String scope, String generation, String base, int revision, long through,
      long createdAt) throws SQLException, InterruptedException {
    Audience audience = audience(scope);
    if (audience == null
        || !java.util.Objects.equals(audience.activeGeneration(), base)
        || audience.revision() != revision - 1) {
      abandon(scope, generation, "BASE_ADVANCED", "resume");
      return;
    }
    Frozen frozen = new Frozen(scope, generation, base, revision, through, through,
        inboundCutoff(scope), Instant.ofEpochMilli(createdAt), audience.conversation());
    Job job = new Job(frozen, lease);
    java.nio.file.Path dir = generationDir(frozen);
    java.nio.file.Path manifestPath = dir.resolve("manifest.json");
    if (!java.nio.file.Files.isRegularFile(manifestPath)) {
      abandon(scope, generation, "MANIFEST_MISSING", "resume");
      return;
    }
    JsonNode manifest;
    try {
      manifest = Json.parse(java.nio.file.Files.readString(manifestPath, StandardCharsets.UTF_8));
    } catch (java.io.IOException | IllegalArgumentException e) {
      abandon(scope, generation, "MANIFEST_INVALID", e.toString());
      return;
    }
    JsonNode files = manifest.path("files");
    if (!files.isObject() || files.isEmpty() || !files.has("_index")) {
      abandon(scope, generation, "MANIFEST_INCOMPLETE", "resume");
      return;
    }
    var rendered = new LinkedHashMap<String, Rendered>();
    var receipts = new LinkedHashMap<String, AlphaEvidence.Ref>();
    var fields = files.fields();
    while (fields.hasNext()) {
      var entry = fields.next();
      String name = entry.getKey();
      JsonNode meta = entry.getValue();
      java.nio.file.Path pagePath = dir.resolve(name + ".md");
      if (!java.nio.file.Files.isRegularFile(pagePath)) {
        abandon(scope, generation, "PAGE_MISSING", name);
        return;
      }
      String markdown;
      try {
        markdown = java.nio.file.Files.readString(pagePath, StandardCharsets.UTF_8);
      } catch (java.io.IOException e) {
        abandon(scope, generation, "PAGE_INVALID", name);
        return;
      }
      byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
      if (meta.has("sha256") && !Json.hash(bytes).equals(meta.path("sha256").asText())) {
        abandon(scope, generation, "PAGE_CORRUPT", name);
        return;
      }
      if (meta.has("codepoints")
          && meta.path("codepoints").asInt() != markdown.codePointCount(0, markdown.length())) {
        abandon(scope, generation, "PAGE_CORRUPT", name);
        return;
      }
      var sourceRefs = new ArrayList<AlphaEvidence.Ref>();
      for (var raw : meta.path("source_refs")) {
        var source = ref(raw);
        if (source != null && !sourceRefs.contains(source)) sourceRefs.add(source);
      }
      JsonNode page = meta.path("page").isObject() ? meta.path("page") : Json.obj("name", name);
      String kind = meta.path("kind").asText(name.startsWith("_index") ? "index" : "topic");
      String description = page.path("description").asText("");
      rendered.put(name, new Rendered(name, kind, markdown, List.copyOf(sourceRefs), page, description));
      var known = meta.path("ref").isObject() ? ref(meta.path("ref")) : receipt(scope, generation, name);
      if (known != null) receipts.put(name, known);
    }
    // 子页先于目录恢复；已完整落盘的根页若 Memory 查无原文，按同键同内容重投一次。
    var order = new ArrayList<>(rendered.values());
    order.sort(Comparator.comparing((Rendered page) -> page.name().equals("_index"))
        .thenComparing(Rendered::name));
    int issued = 0;
    for (var page : order) {
      var ref = receipts.get(page.name());
      boolean reissue = ref == null;
      if (ref != null) {
        var state = pageState(frozen, ref, page.markdown());
        if (state == PageState.MISSING) {
          reissue = true;
        } else if (state != PageState.ONLINE) {
          abandon(scope, generation, state == PageState.MISMATCH
              ? "READBACK_CONTENT" : "READBACK_FAILED", page.name());
          return;
        }
      } else {
        ref = lookupCandidate(scope, generation, page.name());
        if (ref != null) {
          var state = pageState(frozen, ref, page.markdown());
          if (state == PageState.ONLINE) {
            receipts.put(page.name(), ref);
            reissue = false;
          } else if (state != PageState.MISSING) {
            abandon(scope, generation, state == PageState.MISMATCH
                ? "READBACK_CONTENT" : "READBACK_FAILED", page.name());
            return;
          }
        }
      }
      if (!reissue) continue;
      try {
        ref = postCandidate(job, page, page.sourceRefs());
        issued++;
      } catch (BuildFailure failure) {
        abandon(scope, generation, failure.reason, failure.detail);
        return;
      }
      if (pageState(frozen, ref, page.markdown()) != PageState.ONLINE) {
        abandon(scope, generation, "READBACK_MISSING", page.name());
        return;
      }
      receipts.put(page.name(), ref);
    }
    try {
      readback(job, rendered, receipts);
    } catch (BuildFailure failure) {
      abandon(scope, generation, failure.reason, failure.detail);
      return;
    }
    var sources = new ArrayList<AlphaEvidence.Ref>();
    for (var page : rendered.values()) {
      for (var ref : page.sourceRefs()) if (!sources.contains(ref)) sources.add(ref);
    }
    var verified = readRefs(frozen, sources);
    if (verified == null || !verified.keySet().containsAll(sources)) {
      abandon(scope, generation, "SOURCE_CHANGED", "resume");
      return;
    }
    try {
      writeManifest(job, rendered, receipts);
    } catch (BuildFailure failure) {
      abandon(scope, generation, failure.reason, failure.detail);
      return;
    }
    activate(job, "PUBLISHED");
    if (!"ACTIVE".equals(generationState(generation))) return;
    String rootKey = "wiki:" + scope + ":" + generation + ":_index";
    var detail = Json.obj("resume", true, "root_event_id", rootKey,
        "candidate_requests", issued);
    ledger.update("UPDATE wiki_generation SET detail=? WHERE generation_id=?",
        Json.str(detail), generation);
    System.err.println(Json.str(Json.obj("level", "INFO", "code", "WIKI_RESUME",
        "generation_id", generation, "root_event_id", rootKey, "candidate_requests", issued)));
  }

  /** 恢复回读的三种结果：可直接使用、查无原文、内容/权限不符。 */
  private enum PageState { ONLINE, MISSING, MISMATCH, UNKNOWN }

  /** 以明确修订检查一页是否仍以原字节在线；查无原文与内容不符必须区分。 */
  private PageState pageState(Frozen frozen, AlphaEvidence.Ref ref, String markdown)
      throws SQLException, InterruptedException {
    var body = Json.obj("context", context(frozen), "targets", List.of(ref.json()),
        "kind", "HISTORY", "use", "CITE", "as_of_valid", frozen.occurredAt().toString(),
        "start", 0, "length", 16_384);
    var response = memory.read(body);
    if (response.status() != 200) return PageState.UNKNOWN;
    JsonNode item = null;
    for (var row : response.body().path("items")) {
      if (ref.equals(ref(row.path("ref")))) item = row;
    }
    if (item == null || item.path("status").asText().equals("NOT_FOUND")) return PageState.MISSING;
    if (!item.path("status").asText().equals("ONLINE")) return PageState.MISMATCH;
    return item.path("text").asText("").equals(markdown) ? PageState.ONLINE : PageState.MISMATCH;
  }

  /** 读取代状态，用于恢复后决定是否记录成功统计。 */
  private String generationState(String generation) throws SQLException {
    try (var statement = ledger.connection().prepareStatement(
        "SELECT state FROM wiki_generation WHERE generation_id=?")) {
      statement.setString(1, generation);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : "";
      }
    }
  }

  /** 按原 source_instance/event_id 找回候选回执并落盘。 */
  private AlphaEvidence.Ref lookupCandidate(String scope, String generation, String page)
      throws SQLException, InterruptedException {
    String eventId = "wiki:" + scope + ":" + generation + ":" + page;
    var response = memory.lookup(eventId);
    if (response.status() != 200 || !AlphaMemory.durable(response.body())) return null;
    String record = response.body().path("record_id").asText();
    long revision = response.body().path("revision").asLong();
    if (!AlphaControl.RECORD_ID.matcher(record).matches() || revision < 1) return null;
    ledger.update("""
        INSERT OR REPLACE INTO wiki_receipt
          (scope_key,generation_id,page,event_id,record_id,revision,seq)
        VALUES (?,?,?,?,?,?,?)
        """, scope, generation, page, eventId, record, revision,
        response.body().path("seq").asLong());
    return new AlphaEvidence.Ref(record, revision);
  }

  /** 废弃无法恢复的代并保留待办。 */
  private void abandon(String scope, String generation, String reason, String detail)
      throws SQLException {
    ledger.update("UPDATE wiki_generation SET state='ABANDONED', detail=? WHERE generation_id=?",
        detail, generation);
    ledger.update("INSERT INTO wiki_reject VALUES (?,?,?,?,?)",
        scope, generation, reason, detail, System.currentTimeMillis());
  }

  /** 回执含精确来源时才视为登记就绪。 */
  private static boolean ready(JsonNode details) {
    return details.path("record_id").isTextual()
        && AlphaControl.RECORD_ID.matcher(details.path("record_id").asText()).matches()
        && AlphaMemory.integer(details.path("revision"), 1);
  }

  /** 用持久回执补齐原消息登记。 */
  private void fillMessage(String scope, String key, JsonNode details) throws SQLException {
    ledger.update("""
        UPDATE wiki_inbound SET record_id=?,record_rev=?,ready=1
         WHERE scope_key=? AND event_key=?
        """, details.path("record_id").asText(), details.path("revision").asLong(), scope, key);
  }

  /** 用持久回执补齐更正登记。 */
  private void fillCorrection(String scope, String key, String kind, JsonNode details) throws SQLException {
    String record = details.path("record_id").asText();
    long revision = details.path("revision").asLong();
    if (kind.equals("INVALIDATION")) {
      ledger.update("""
          UPDATE wiki_inbound SET record_id=?,record_rev=?,target_id=?,target_rev=?,ready=1
           WHERE scope_key=? AND event_key=?
          """, record, revision, record, revision, scope, key);
    } else {
      ledger.update("""
          UPDATE wiki_inbound SET record_id=?,record_rev=?,ready=1
           WHERE scope_key=? AND event_key=?
          """, record, revision, scope, key);
    }
  }

  /** 把适配器首收时间转为积压年龄使用的墙钟毫秒。 */
  private static long arrived(String received) {
    try {
      return Instant.parse(received).toEpochMilli();
    } catch (java.time.format.DateTimeParseException e) {
      return System.currentTimeMillis();
    }
  }

  /** 首次入站或恢复时建立单调钟基线；墙钟只用于重启时还原一次积压年龄。 */
  private long monotonicArrival(String scope, String eventKey, long arrivedAtWall) {
    String key = arrivalKey(scope, eventKey);
    Long known = acceptedNanos.get(key);
    if (known != null) return known;
    long ageNanos = Math.max(0, System.currentTimeMillis() - arrivedAtWall) * 1_000_000L;
    long value = System.nanoTime() - ageNanos;
    acceptedNanos.put(key, value);
    return value;
  }

  /** 组合受众与事件键，避免不同受众同键共用积压年龄。 */
  private static String arrivalKey(String scope, String eventKey) {
    return scope + "\u0000" + eventKey;
  }

  /** 查询或创建受众目录并返回作用域键。 */
  private String ensureAudience(String conversation) throws SQLException {
    String scope = scopeKey(config.character(), stream, conversation);
    ledger.update("""
        INSERT OR IGNORE INTO wiki_audience
          (scope_key,character_id,stream_id,conversation_id,first_seen_at)
        VALUES (?,?,?,?,?)
        """, scope, config.character(), stream, conversation, System.currentTimeMillis());
    return scope;
  }

  /** 在指定受众队列入站顺序中登记一条待提交事件。 */
  private void enqueue(String scope, String eventKey, long inbound, String kind,
      Integer codepoints) throws SQLException {
    ledger.update("""
        INSERT OR IGNORE INTO wiki_inbound
          (scope_key,event_key,inbound_seq,kind,arrived_at,codepoints,ready,consumed)
        VALUES (?,?,?,?,?,?,0,0)
        """, scope, eventKey, inbound, kind, System.currentTimeMillis(), codepoints);
    acceptedNanos.putIfAbsent(arrivalKey(scope, eventKey), System.nanoTime());
  }

  /** 读取受众目录，不存在时返回空值。 */
  private Audience audience(String scope) throws SQLException {
    try (var statement = ledger.connection().prepareStatement(
        "SELECT * FROM wiki_audience WHERE scope_key=?")) {
      statement.setString(1, scope);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? readAudience(rows) : null;
      }
    }
  }

  /** 列出全部已登记受众。 */
  private List<String> scopes() throws SQLException {
    var result = new ArrayList<String>();
    try (var statement = ledger.connection().createStatement();
         var rows = statement.executeQuery("SELECT scope_key FROM wiki_audience ORDER BY rowid")) {
      while (rows.next()) result.add(rows.getString(1));
    }
    return result;
  }

  /** 取受众队首尚未消费的入站事件。 */
  private Inbound firstUnconsumed(String scope) throws SQLException {
    try (var statement = ledger.connection().prepareStatement("""
        SELECT * FROM wiki_inbound WHERE scope_key=? AND consumed=0
         ORDER BY inbound_seq LIMIT 1
        """)) {
      statement.setString(1, scope);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? readInbound(rows) : null;
      }
    }
  }

  /** 列出尚未被任何发布代消费的事实变更，按受众序号升序。 */
  private List<Change> pendingChanges(String scope) throws SQLException {
    var result = new ArrayList<Change>();
    try (var statement = ledger.connection().prepareStatement("""
        SELECT * FROM wiki_change WHERE scope_key=? AND consumed_gen IS NULL ORDER BY seq
        """)) {
      statement.setString(1, scope);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) result.add(readChange(rows));
      }
    }
    return result;
  }

  /** 读取已登记的来源授权，供撤权定位受众。 */
  private record Grant(String scope, String recordId, long revision) {}

  /** 读取授权映射，不存在时返回空值。 */
  private Grant grant(String grantId) throws SQLException {
    try (var statement = ledger.connection().prepareStatement(
        "SELECT scope_key,record_id,record_rev FROM wiki_grant WHERE grant_id=?")) {
      statement.setString(1, grantId);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? new Grant(rows.getString(1), rows.getString(2), rows.getLong(3)) : null;
      }
    }
  }

  /** 从冻结请求读取规范会话标识。 */
  private static String conversationOf(String request) {
    return Json.parse(request).path("context").path("conversation_id").asText();
  }

  /** 还原受众目录行。 */
  private static Audience readAudience(ResultSet row) throws SQLException {
    return new Audience(row.getString("scope_key"), row.getString("character_id"),
        row.getString("stream_id"), row.getString("conversation_id"),
        row.getLong("fact_watermark"), row.getLong("committed_seq"), row.getInt("revision"),
        row.getString("active_generation"), row.getString("state"), row.getLong("first_seen_at"));
  }

  /** 还原待提交入站行。 */
  private static Inbound readInbound(ResultSet row) throws SQLException {
    long recordRev = row.getLong("record_rev");
    Long record = row.wasNull() ? null : recordRev;
    long targetRev = row.getLong("target_rev");
    Long target = row.wasNull() ? null : targetRev;
    long codepoints = row.getLong("codepoints");
    Integer code = row.wasNull() ? null : (int) codepoints;
    return new Inbound(row.getString("scope_key"), row.getString("event_key"),
        row.getLong("inbound_seq"), row.getString("kind"), row.getString("record_id"), record,
        row.getString("target_id"), target, row.getLong("arrived_at"), code,
        row.getInt("ready") != 0, row.getInt("consumed") != 0);
  }

  /** 还原已提交事实变更行。 */
  private static Change readChange(ResultSet row) throws SQLException {
    long recordRev = row.getLong("record_rev");
    long targetRev = row.getLong("target_rev");
    Long target = row.wasNull() ? null : targetRev;
    long codepoints = row.getLong("codepoints");
    Integer code = row.wasNull() ? null : (int) codepoints;
    return new Change(row.getString("scope_key"), row.getLong("seq"), row.getString("event_key"),
        row.getString("kind"), row.getString("record_id"), recordRev,
        row.getString("target_id"), target, row.getLong("arrived_at"), code);
  }
}
