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
      long throughSeq, long factWatermark, long inboundSeq, Instant occurredAt, List<Change> changes) {}

  /** 一条模型给出的单行事实及其全部原始出处。 */
  record Fact(String text, List<AlphaEvidence.Ref> refs) {}

  /** 模型整理出的专题页。 */
  record Page(String name, String title, String description, List<Fact> facts, List<String> links) {}

  /** 已渲染的页面字节及其提交依赖。 */
  record Rendered(String name, String kind, String markdown, List<AlphaEvidence.Ref> sourceRefs,
      JsonNode page) {
    /** 目录页在子页回执到齐后补全直接依赖。 */
    Rendered withSourceRefs(List<AlphaEvidence.Ref> refs) {
      return new Rendered(name, kind, markdown, refs, page);
    }
  }

  /** 后台整理任务的状态。 */
  private static final class Job {
    final Frozen frozen;
    String phase = "analyze";
    java.util.concurrent.Future<String> future;
    JsonNode notes;
    List<AlphaEvidence.Ref> liveRefs = List.of();
    boolean stale;
    long lease;

    Job(Frozen frozen, long lease) {
      this.frozen = frozen;
      this.lease = lease;
    }
  }

  private final AlphaConfig config;
  private final AlphaLedger ledger;
  private final AlphaMemory memory;
  private final AlphaModel model;
  private final String stream;
  private final Map<String, String> workerState = new HashMap<>();
  private final Map<String, Long> retryAfter = new HashMap<>();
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
  }

  /** 首次接受控制命令时登记其影响的受众与变更类型。 */
  void onControlAccepted(AlphaControl control) throws SQLException {
    Long inbound = ledger.inboundSeq(control.key());
    if (inbound == null) return;
    String path = control.path();
    if (path.startsWith(AlphaControl.GRANTS) && path.endsWith("/revoke")) {
      String grantId = control.request().path("grant_id").asText();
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
    if (path.startsWith(AlphaControl.GRANTS) && path.endsWith("/revoke")) {
      String grantId = path.substring(AlphaControl.GRANTS.length() + 1,
          path.length() - "/revoke".length());
      var grant = grant(grantId);
      if (grant == null) return;
      ledger.update("""
          UPDATE wiki_inbound SET target_id=?, target_rev=?, ready=1
           WHERE scope_key=? AND event_key=?
          """, grant.recordId(), grant.revision(), grant.scope(), entry.key());
      ledger.update("DELETE FROM wiki_grant WHERE grant_id=?", grantId);
    }
  }

  /** 前台到达时撤销后台提交资格并让出推理槽；迟到回执按租约代际丢弃。 */
  void preempt() {
    lease++;
    Job job = current;
    if (job != null && !job.stale) {
      job.stale = true;
      workerState.put(job.frozen.scopeKey(), "WAITING");
    }
  }

  /** 是否仍有真实 HTTP 模型调用在途；前台须等其返回后才能占用同一槽。 */
  boolean wireBusy() {
    Job job = current;
    return job != null && job.future != null && !job.future.isDone();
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
      long oldest = pending.stream().mapToLong(Change::arrivedAt).min().orElse(System.currentTimeMillis());
      result.put("oldest_pending_ms", Math.max(0, System.currentTimeMillis() - oldest));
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
    if (job.future != null && !job.future.isDone()) return;
    if (job.future != null) {
      String raw;
      try {
        raw = job.future.get();
      } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
        if (!job.stale) fail(job, "MODEL_FAILURE", e.toString());
        else current = null;
        return;
      }
      job.future = null;
      if (job.stale || job.lease != lease) {
        current = null;
        return;
      }
      if (job.phase.equals("analyze")) {
        job.notes = parseNotes(raw);
        if (job.notes == null) {
          fail(job, "ANALYZE_INVALID", raw);
          return;
        }
        job.phase = "organize";
        job.future = model.submit("dream_organize", context(job.frozen),
            organizeInput(job));
        return;
      }
      if (job.phase.equals("organize")) {
        build(job, raw);
      }
    }
  }

  /** 前台真正空闲时按 32 条 / 600 秒 / 60 秒门槛挑选受众；批次之间轮转。 */
  private void schedule() throws SQLException, InterruptedException {
    long now = System.currentTimeMillis();
    record Ready(String scope, long oldest, String conversation, int count) {}
    var ready = new ArrayList<Ready>();
    for (var scope : scopes()) {
      Audience audience = audience(scope);
      if (audience == null) continue;
      Long retry = retryAfter.get(scope);
      if (retry != null && now < retry) continue;
      var pending = pendingChanges(scope);
      if (pending.isEmpty()) continue;
      long oldest = pending.stream().mapToLong(Change::arrivedAt).min().orElse(now);
      boolean threshold = pending.size() >= BATCH || now - oldest >= Duration.ofSeconds(600).toMillis();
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
        audience.revision() + 1, through, through, inboundCutoff(scope), Instant.now(), batch);
    ledger.update("""
        INSERT INTO wiki_generation
          (generation_id,scope_key,base_generation,revision,fact_watermark,through_seq,state,created_at)
        VALUES (?,?,?,?,?,?,?,?)
        """, generationId, scope, audience.activeGeneration(), frozen.revision(), through, through,
        "BUILDING", System.currentTimeMillis());
    Job job = new Job(frozen, lease);
    current = job;
    workerState.put(scope, "BUILDING");
    var live = liveRefs(scope, through);
    if (live.isEmpty()) {
      publishEmpty(job);
      return;
    }
    var items = readRefs(frozen, live);
    if (items == null) {
      fail(job, "READ_FAILED", "material");
      return;
    }
    var online = new ArrayList<AlphaEvidence.Ref>();
    for (var ref : live) {
      var item = items.get(ref);
      if (item != null && item.path("status").asText().equals("ONLINE")) online.add(ref);
    }
    if (online.isEmpty()) {
      publishEmpty(job);
      return;
    }
    for (var ref : online) {
      Integer cp = codepointLength(frozen, ref, items.get(ref));
      if (cp != null) {
        ledger.update("""
            UPDATE wiki_change SET codepoints=?
             WHERE scope_key=? AND record_id=? AND record_rev=? AND codepoints IS NULL
            """, cp, scope, ref.id(), ref.revision());
      }
    }
    job.liveRefs = List.copyOf(online);
    job.phase = "analyze";
    job.future = model.submit("dream_analyze", context(frozen), materialInput(job, items, false));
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
    try {
      Map<String, Rendered> rendered = render(pages, job.frozen.revision());
      stage(job, rendered);
      Map<String, AlphaEvidence.Ref> receipts = submit(job, rendered);
      readback(job, rendered, receipts);
      writeManifest(job, rendered, receipts);
      activate(job, "PUBLISHED");
    } catch (BuildFailure failure) {
      fail(job, failure.reason, failure.detail);
    }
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

  /** 渲染专题页与目录页，保证 UTF-8 LF 与单个结尾换行。 */
  private Map<String, Rendered> render(List<Page> pages, int revision) throws BuildFailure {
    var topics = new ArrayList<Page>(pages);
    topics.sort(Comparator.comparing(Page::name));
    var rendered = new LinkedHashMap<String, Rendered>();
    for (var page : topics) {
      String markdown = topicMarkdown(page, revision);
      int codepoints = markdown.codePointCount(0, markdown.length());
      if (codepoints > 16_384) throw new BuildFailure("PAGE_OVERSIZE", page.name());
      var refs = new ArrayList<AlphaEvidence.Ref>();
      for (var fact : page.facts()) for (var ref : fact.refs()) if (!refs.contains(ref)) refs.add(ref);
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
          List.copyOf(refs), structured));
    }
    var entries = new ArrayList<JsonNode>();
    for (var page : topics) entries.add(Json.obj("name", page.name(), "description", page.description()));
    String index = indexMarkdown(topics);
    if (index.codePointCount(0, index.length()) > 16_384)
      throw new BuildFailure("INDEX_OVERSIZE", "_index");
    var indexPage = Json.obj("name", "_index");
    var indexEntries = indexPage.putArray("entries");
    entries.forEach(indexEntries::add);
    rendered.put("_index", new Rendered("_index", "index", index, List.of(), indexPage));
    return rendered;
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

  /** 生成目录页 Markdown，仅列本代现存子页。 */
  private static String indexMarkdown(List<Page> pages) {
    var text = new StringBuilder("# 专题索引\n\n");
    for (var page : pages) {
      text.append("- [[").append(page.name()).append("]]　")
          .append(page.description()).append('\n');
    }
    return text.toString();
  }

  /** 先把本代身份、页面与草稿清单落盘，再开始发出候选请求。 */
  private void stage(Job job, Map<String, Rendered> pages) throws SQLException, InterruptedException {
    try {
      java.nio.file.Path dir = generationDir(job.frozen);
      java.nio.file.Files.createDirectories(dir);
      for (var page : pages.values()) {
        writeAtomic(dir.resolve(page.name() + ".md"),
            page.markdown().getBytes(StandardCharsets.UTF_8));
      }
      var draft = manifest(job.frozen, pages, Map.of());
      writeAtomic(dir.resolve("manifest.json"), Json.str(draft).getBytes(StandardCharsets.UTF_8));
    } catch (java.io.IOException e) {
      throw new BuildFailure("STAGE_IO", e.toString());
    }
    ledger.update("UPDATE wiki_generation SET state='STAGED' WHERE generation_id=?",
        job.frozen.generationId());
  }

  /** 子页先提交，目录最后提交；每页回执先落盘再继续。 */
  private Map<String, AlphaEvidence.Ref> submit(Job job, Map<String, Rendered> pages)
      throws SQLException, InterruptedException {
    var receipts = new LinkedHashMap<String, AlphaEvidence.Ref>();
    for (var page : pages.values()) {
      if (page.name().equals("_index")) continue;
      receipts.put(page.name(), candidate(job, page, page.sourceRefs()));
    }
    var childRefs = new ArrayList<AlphaEvidence.Ref>();
    for (var name : pages.keySet().stream().filter(name -> !name.equals("_index")).sorted().toList()) {
      childRefs.add(receipts.get(name));
    }
    Rendered index = pages.get("_index");
    var indexPage = index.withSourceRefs(List.copyOf(childRefs));
    pages.put("_index", indexPage);
    receipts.put("_index", candidate(job, indexPage, childRefs));
    return receipts;
  }

  /** 提交单页候选；响应丢失时先按同键查回执，409 直接废弃本代。 */
  private AlphaEvidence.Ref candidate(Job job, Rendered page, List<AlphaEvidence.Ref> refs)
      throws SQLException, InterruptedException {
    var existing = receipt(job.frozen.scopeKey(), job.frozen.generationId(), page.name());
    if (existing != null) return existing;
    String eventId = "wiki:" + job.frozen.scopeKey() + ":" + job.frozen.generationId() + ":" + page.name();
    var body = Json.obj("context", context(job.frozen), "source_instance", config.source(),
        "event_id", eventId, "kind", "summary", "author", "MASTER", "topic", page.name(),
        "content", page.markdown(), "occurred_at", job.frozen.occurredAt().toString());
    var sourceRefs = body.putArray("source_refs");
    for (var ref : refs) sourceRefs.add(ref.json());
    for (int attempt = 0; attempt < 2; attempt++) {
      var response = memory.candidates(body);
      if (response.status() == 200 && AlphaMemory.durable(response.body())) {
        return persistReceipt(job, page.name(), eventId, response.body());
      }
      if (response.status() == 409) {
        throw new BuildFailure("CONFLICT", eventId);
      }
      if (response.status() == 0 || response.status() >= 500) {
        var lookup = memory.lookup(eventId);
        if (lookup.status() == 200 && AlphaMemory.durable(lookup.body()))
          return persistReceipt(job, page.name(), eventId, lookup.body());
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

  /** 逐页按清单明确修订回读 Memory 副本并比较本地字节、哈希与码点数。 */
  private void readback(Job job, Map<String, Rendered> pages,
      Map<String, AlphaEvidence.Ref> receipts) throws SQLException, InterruptedException {
    for (var page : pages.values()) {
      var ref = receipts.get(page.name());
      if (ref == null) throw new BuildFailure("READBACK_MISSING", page.name());
      var body = Json.obj("context", context(job.frozen),
          "targets", List.of(ref.json()), "kind", "HISTORY", "use", "CITE",
          "as_of_valid", job.frozen.occurredAt().toString(), "start", 0, "length", 16_384);
      var response = memory.read(body);
      if (response.status() != 200) throw new BuildFailure("READBACK_FAILED", page.name());
      JsonNode item = null;
      for (var row : response.body().path("items")) {
        var got = ref(row.path("ref"));
        if (ref.equals(got)) item = row;
      }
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
    var audience = audienceOrEmpty(frozen.scopeKey());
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
    retryAfter.remove(frozen.scopeKey());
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
    retryAfter.remove(frozen.scopeKey());
    workerState.put(frozen.scopeKey(), "IDLE");
  }

  /** 记录拒绝原因、废弃本代并执行有界退避，待办保持原样。 */
  private void fail(Job job, String reason, String detail) throws SQLException {
    Frozen frozen = job == null ? null : job.frozen;
    if (frozen != null) {
      ledger.update("UPDATE wiki_generation SET state='ABANDONED', detail=? WHERE generation_id=?",
          detail, frozen.generationId());
      ledger.update("INSERT INTO wiki_reject VALUES (?,?,?,?,?)",
          frozen.scopeKey(), frozen.generationId(), reason, detail, System.currentTimeMillis());
      int count = failures.merge(frozen.scopeKey(), 1, Integer::sum);
      long delay = Math.min(60_000L, 1_000L << Math.min(count, 6));
      retryAfter.put(frozen.scopeKey(), System.currentTimeMillis() + delay);
      workerState.put(frozen.scopeKey(), "BACKOFF");
    }
    current = null;
  }

  /** 计算批次可引用的最新来源：同记录后到的修订或撤权覆盖先前来源。 */
  private List<AlphaEvidence.Ref> liveRefs(String scope, long through) throws SQLException {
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
    var result = new ArrayList<AlphaEvidence.Ref>();
    for (var change : latest.values()) {
      if (change.kind().equals("SOURCE"))
        result.add(new AlphaEvidence.Ref(change.recordId(), change.recordRev()));
    }
    return List.copyOf(result);
  }

  /** 按精确 ref 读取本批材料，只接受当前受众可 CITE 的 ONLINE 项。 */
  private Map<AlphaEvidence.Ref, JsonNode> readRefs(Frozen frozen, List<AlphaEvidence.Ref> refs)
      throws SQLException, InterruptedException {
    String conversation = audienceOrEmpty(frozen.scopeKey()).path("conversation_id").asText();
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
      throws SQLException, InterruptedException {
    String text = item.path("text").asText("");
    int first = text.codePointCount(0, text.length());
    if (first < 16_384) return first;
    String conversation = audienceOrEmpty(frozen.scopeKey()).path("conversation_id").asText();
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
    var audience = audienceOrEmpty(frozen.scopeKey());
    String conversation = audience.path("conversation_id").asText();
    return Json.obj("character_id", config.character(), "conversation_id", conversation,
        "session_id", conversation, "role", "MASTER", "actor_id", config.account());
  }

  /** 构造分析/整理输入；MIXED 只提供已确认 fact_spans 的子串，引用仍指向整条原文。 */
  private ObjectNode materialInput(Job job, Map<AlphaEvidence.Ref, JsonNode> items, boolean organize)
      throws SQLException {
    var input = Json.obj("generation_id", job.frozen.generationId(),
        "audience", audienceOrEmpty(job.frozen.scopeKey()));
    if (organize && job.notes != null) input.set("notes", job.notes.path("notes"));
    var facts = input.putArray("facts");
    for (var ref : job.liveRefs) {
      var item = items.get(ref);
      if (item == null) continue;
      var row = facts.addObject();
      row.put("record_id", ref.id());
      row.put("revision", ref.revision());
      row.put("text", materialText(job, ref, item.path("text").asText("")));
      row.set("source_refs", item.path("source_refs"));
    }
    return input;
  }

  /** 从本批变更找到 MIXED 归类，只拼接已确认的新增陈述子串。 */
  private String materialText(Job job, AlphaEvidence.Ref ref, String whole) throws SQLException {
    String eventKey = null;
    for (var change : job.frozen.changes()) {
      if (change.recordId().equals(ref.id()) && change.recordRev() == ref.revision()) {
        eventKey = change.eventKey();
      }
    }
    if (eventKey == null) return whole;
    String label = ledger.classification(eventKey);
    if (!"MIXED".equals(label)) return whole;
    var spans = spans(eventKey);
    if (spans.isEmpty()) return whole;
    var parts = new ArrayList<String>();
    for (var span : spans) parts.add(sliceByCodepoints(whole, span[0], span[1]));
    return String.join("\n", parts);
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

  /** 按 Unicode 码点截取零基半开区间。 */
  private static String sliceByCodepoints(String text, int start, int end) {
    int total = text.codePointCount(0, text.length());
    int from = Math.max(0, Math.min(start, total));
    int to = Math.max(from, Math.min(end, total));
    int fromIndex = text.offsetByCodePoints(0, from);
    int toIndex = text.offsetByCodePoints(0, to);
    return text.substring(fromIndex, toIndex);
  }

  /** 整理阶段沿冻结材料与笔记构造同一输入的后续调用。 */
  private ObjectNode organizeInput(Job job) {
    var input = Json.obj("generation_id", job.frozen.generationId(),
        "audience", audienceOrEmpty(job.frozen.scopeKey()));
    if (job.notes != null) input.set("notes", job.notes.path("notes"));
    var facts = input.putArray("facts");
    for (var ref : job.liveRefs) {
      var row = facts.addObject();
      row.put("record_id", ref.id());
      row.put("revision", ref.revision());
    }
    return input;
  }

  /** 读取受众身份结构，缺失时返回空对象。 */
  private ObjectNode audienceOrEmpty(String scope) {
    try {
      Audience audience = audience(scope);
      if (audience == null) return Json.obj();
      return Json.obj("character_id", audience.character(), "stream_id", audience.stream(),
          "conversation_id", audience.conversation());
    } catch (SQLException e) {
      return Json.obj();
    }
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
    long now = System.currentTimeMillis();
    for (var scope : scopes()) {
      if (current != null && current.frozen.scopeKey().equals(scope)) {
        workerState.put(scope, current.phase.equals("organize") ? "VERIFYING" : "BUILDING");
        continue;
      }
      Long retry = retryAfter.get(scope);
      if (retry != null && now < retry) {
        workerState.put(scope, "BACKOFF");
        continue;
      }
      workerState.put(scope, pendingChanges(scope).isEmpty() ? "IDLE" : "WAITING");
    }
  }

  /** 本代构建被拒绝的原因。 */
  private static final class BuildFailure extends RuntimeException {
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
  void recover() throws SQLException {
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
      if (path.startsWith(AlphaControl.GRANTS) && path.endsWith("/revoke")) {
        String grantId = details.path("grant_id").asText();
        var grant = grant(grantId);
        if (grant == null) continue;
        ledger.update("""
            INSERT OR IGNORE INTO wiki_inbound
              (scope_key,event_key,inbound_seq,kind,arrived_at,codepoints,ready,consumed)
            VALUES (?,?,?,?,?,?,?,0)
            """, grant.scope(), event.key(), inbound, "INVALIDATION", arrived, null,
            durable ? 1 : 0);
        if (durable) {
          ledger.update("""
              UPDATE wiki_inbound SET record_id=?,record_rev=?,target_id=?,target_rev=?,ready=1
               WHERE scope_key=? AND event_key=?
              """, grant.recordId(), grant.revision(), grant.recordId(), grant.revision(),
              grant.scope(), event.key());
          ledger.update("DELETE FROM wiki_grant WHERE grant_id=?", grantId);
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
