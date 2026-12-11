package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
      long arrivedAt, boolean ready, boolean consumed) {}

  /** 已分配受众序号、尚未被发布代消费的事实变更。 */
  record Change(String scopeKey, long seq, String eventKey, String kind, String recordId,
      long recordRev, String targetId, Long targetRev, long arrivedAt) {}

  /** 一次批次冻结的输入。 */
  record Frozen(String scopeKey, String generationId, String baseGeneration, int revision,
      long throughSeq, long factWatermark, long inboundSeq, Instant occurredAt, List<Change> changes) {}

  /** 后台整理任务的状态。 */
  private static final class Job {
    final Frozen frozen;
    String phase = "analyze";
    java.util.concurrent.Future<String> future;
    JsonNode notes;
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
  private final Map<String, Job> jobs = new LinkedHashMap<>();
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
    ledger.update("""
        INSERT OR IGNORE INTO wiki_inbound
          (scope_key,event_key,inbound_seq,kind,arrived_at,ready,consumed)
        VALUES (?,?,?,?,?,0,0)
        """, scope, key, inbound, "MESSAGE", arrived);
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
      enqueue(grant.scope(), control.key(), inbound, "INVALIDATION");
      return;
    }
    if (path.equals(AlphaControl.GRANTS)) {
      String target = control.request().path("target_conversation_id").asText();
      if (!config.allowsConversation(target)) return;
      String scope = ensureAudience(target);
      enqueue(scope, control.key(), inbound, "SOURCE");
      return;
    }
    if (path.equals(AlphaControl.CORRECTIONS)) {
      String kind = "RETRACT".equals(control.request().path("operation").asText())
          ? "INVALIDATION" : "SOURCE";
      String scope = ensureAudience(control.event().conversation());
      enqueue(scope, control.key(), inbound, kind);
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
        ledger.update("""
            UPDATE wiki_inbound SET record_id=?, record_rev=?, ready=1
             WHERE scope_key=? AND event_key=?
            """, record, revision, scope, entry.key());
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
    for (var job : jobs.values()) {
      if (!job.stale) {
        job.stale = true;
        workerState.put(job.frozen.scopeKey(), "WAITING");
      }
    }
  }

  /** 是否仍有真实 HTTP 模型调用在途；前台须等其返回后才能占用同一槽。 */
  boolean wireBusy() {
    for (var job : jobs.values()) {
      if (job.future != null && !job.future.isDone()) return true;
    }
    return false;
  }

  /** 由会话线程推进提交器、后台任务与空闲调度。 */
  void tick(boolean foregroundIdle) throws SQLException, InterruptedException {
    commitAll();
    advance();
    if (foregroundIdle) {
      if (!idleKnown) {
        idleSince = System.nanoTime();
        idleKnown = true;
      }
    } else {
      idleKnown = false;
    }
    if (foregroundIdle) schedule();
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
        ledger.transaction(() -> {
          ledger.update("""
              INSERT INTO wiki_change
                (scope_key,seq,event_key,kind,record_id,record_rev,target_id,target_rev,arrived_at)
              VALUES (?,?,?,?,?,?,?,?,?)
              """, scope, seq, head.eventKey(), head.kind(), head.recordId(), head.recordRev(),
              head.targetId(), head.targetRev(), head.arrivedAt());
          ledger.update("UPDATE wiki_audience SET committed_seq=? WHERE scope_key=?", seq, scope);
          ledger.update("UPDATE wiki_inbound SET consumed=1 WHERE scope_key=? AND event_key=?",
              scope, head.eventKey());
        });
      }
    }
  }

  /** 当前没有在途模型调用时推进一个已到期的后台任务。 */
  private void advance() {
    // 构建流程在后续步骤补齐。
  }

  /** 前台真正空闲时按 32 条 / 600 秒 / 60 秒门槛挑选受众；批次之间轮转。 */
  private void schedule() {
    // 构建流程在后续步骤补齐。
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
  private void enqueue(String scope, String eventKey, long inbound, String kind) throws SQLException {
    ledger.update("""
        INSERT OR IGNORE INTO wiki_inbound
          (scope_key,event_key,inbound_seq,kind,arrived_at,ready,consumed)
        VALUES (?,?,?,?,?,0,0)
        """, scope, eventKey, inbound, kind, System.currentTimeMillis());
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
    return new Inbound(row.getString("scope_key"), row.getString("event_key"),
        row.getLong("inbound_seq"), row.getString("kind"), row.getString("record_id"), record,
        row.getString("target_id"), target, row.getLong("arrived_at"),
        row.getInt("ready") != 0, row.getInt("consumed") != 0);
  }

  /** 还原已提交事实变更行。 */
  private static Change readChange(ResultSet row) throws SQLException {
    long recordRev = row.getLong("record_rev");
    long targetRev = row.getLong("target_rev");
    Long target = row.wasNull() ? null : targetRev;
    return new Change(row.getString("scope_key"), row.getLong("seq"), row.getString("event_key"),
        row.getString("kind"), row.getString("record_id"), recordRev,
        row.getString("target_id"), target, row.getLong("arrived_at"));
  }
}
