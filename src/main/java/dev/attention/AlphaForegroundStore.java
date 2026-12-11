package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 持久保存前台进度、动作、催办和渠道回执，与入账共用 SQLite 连接。 */
final class AlphaForegroundStore {
  private static final String TASKS = """
      SELECT f.*, e.chat_type,e.chat_id,e.reply_id,e.first_received_at,e.request,e.details,
             e.state AS ingest_state, c.classification FROM foreground f JOIN events e USING(event_id)
       LEFT JOIN alpha_classification c USING(event_id)
      """;
  private static final String ACTIONS = """
      SELECT a.* FROM foreground_actions a JOIN events e USING(event_id)
      """;

  /** 从已验证的评分结果保存一次消息归类，供问答和后台共用。 */
  void classify(String eventId, AlphaClassification classification) throws SQLException {
    try (var statement = ledger.connection().prepareStatement("""
        INSERT INTO alpha_classification(event_id, classification, fact_spans)
        VALUES (?, ?, ?) ON CONFLICT(event_id) DO NOTHING
        """)) {
      statement.setString(1, eventId);
      statement.setString(2, classification.kind().name());
      statement.setString(3, Json.str(classification.spans()));
      statement.executeUpdate();
    }
  }

  /** 前台任务及其已冻结输入和最后提交的步骤。 */
  record Task(String id, String chatType, String chatId, String replyId, Instant received,
      JsonNode request, JsonNode receipt, String ingest, JsonNode attention, JsonNode modelTimes, String state,
      int count, JsonNode checkpoint, boolean criticalConsumed, String classification) {
    /** 返回冻结上下文绑定的渠道会话。 */
    String audience() { return request.path("context").path("conversation_id").asText(); }

    /** 返回冻结的任务类型。 */
    String type() { return attention.path("type").asText("message"); }

    /** 区分还可接受调度或催办的任务。 */
    boolean open() { return !List.of("DONE", "ATTACHED", "FAILED", "EXPIRED").contains(state); }

    /** 判断当前时刻是否满足外部输入指定的资格区间。 */
    boolean eligible(Instant now) {
      Instant start = time("notBefore");
      return (start == null || !now.isBefore(start)) && !expired(now);
    }

    /** 读取渠道声明的时刻或模型基于首收时间解析的时刻。 */
    Instant time(String field) {
      Instant explicit = AlphaAttention.time(attention, field);
      JsonNode derived = modelTimes.path(field);
      return explicit != null ? explicit : derived.isTextual() ? Instant.parse(derived.textValue()) : null;
    }

    /** 判断该任务是否已达到不可继续执行的时刻。 */
    boolean expired(Instant now) {
      Instant end = time("expires");
      return end != null && !now.isBefore(end);
    }
  }

  /** 本地原子提交的动作，保存引文与全部推理依赖。 */
  record Action(String key, String event, String kind, int index, String content,
      JsonNode citations, JsonNode dependencies, String delivery, String receipt) {}

  private final AlphaLedger ledger;

  /** 使用会话已持有的单写者账本。 */
  AlphaForegroundStore(AlphaLedger ledger) { this.ledger = ledger; }

  /** 读取指定事件的前台状态。 */
  Task task(String id) throws SQLException {
    var rows = tasks(TASKS + " WHERE event_id=?", id);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  /** 按稳定次序读取尚未终止的前台任务。 */
  List<Task> openTasks() throws SQLException {
    return tasks(TASKS + """
         WHERE f.state IN ('PENDING','READY','RUNNING','PAUSED')
           AND e.state IN ('DURABLE','PENDING') ORDER BY e.rowid
        """);
  }

  /** 查找同一会话中可能补充当前任务的已入账事实。 */
  List<Task> relatedCandidates(Task target) throws SQLException {
    return tasks(TASKS + """
        WHERE e.chat_type=? AND e.chat_id=? AND e.event_id<>? AND e.state='DURABLE'
          AND (e.reply_id IS NOT NULL OR json_array_length(f.attention,'$.relatedIds')>0)
        ORDER BY e.rowid
        """, target.chatType(), target.chatId(), target.id());
  }

  /** 读取动作序列，供进度出口和可见现场组装。 */
  List<Action> actions(String event) throws SQLException {
    return actions(ACTIONS + " WHERE a.event_id=? ORDER BY a.step", event);
  }

  /** 按账本首次提交次序查找本会话的待发动作。 */
  List<Action> queued(String type, String id) throws SQLException {
    return actions(ACTIONS + " WHERE e.chat_type=? AND e.chat_id=? AND a.delivery='QUEUED' ORDER BY a.rowid",
        type, id);
  }

  /** 仅允许本受众访问已交给适配器的动作。 */
  Action attempted(String type, String id, String key) throws SQLException {
    var rows = actions(ACTIONS + """
         WHERE e.chat_type=? AND e.chat_id=? AND a.action_key=?
           AND a.delivery IN ('ATTEMPTED','SENT','FAILED')
        """, type, id, key);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  /** 使生命周期状态在重启和进度查询时可见。 */
  void state(String event, String state) throws SQLException {
    ledger.update("UPDATE foreground SET state=? WHERE event_id=?", state, event);
  }

  /** 对显式加急保留一次性消费记录，防止重启重复抢占。 */
  void consumeCritical(String event, List<String> targets) throws SQLException {
    ledger.transaction(() -> {
      for (String id : targets)
        ledger.update("INSERT OR IGNORE INTO foreground_urgent VALUES (?)", id);
      ledger.update("UPDATE foreground SET critical_consumed=1 WHERE event_id=?", event);
    });
  }

  /** 恢复已登记且尚未结束的加急目标。 */
  List<String> urgent() throws SQLException {
    try (var sql = ledger.connection().createStatement();
         var rows = sql.executeQuery("SELECT event_id FROM foreground_urgent ORDER BY rowid")) {
      var ids = new ArrayList<String>();
      while (rows.next()) ids.add(rows.getString(1));
      return ids;
    }
  }

  /** 移除已终止的加急目标。 */
  void clearUrgency(String event) throws SQLException {
    ledger.update("DELETE FROM foreground_urgent WHERE event_id=?", event);
  }

  /** 读取上次的前台焦点。 */
  String focus() throws SQLException {
    try (var sql = ledger.connection().createStatement();
         var rows = sql.executeQuery("SELECT event_id FROM foreground_focus WHERE single=1")) {
      return rows.next() ? rows.getString(1) : null;
    }
  }

  /** 保存当前焦点，允许进程在冷却期内继续同一任务。 */
  void focus(String event) throws SQLException {
    ledger.update("""
        INSERT INTO foreground_focus VALUES (1,?)
        ON CONFLICT(single) DO UPDATE SET event_id=excluded.event_id
        """, event);
  }

  /** 已失败的评分尝试和仅供该评分分支使用的反馈。 */
  record ScoreRepair(Instant dispatched, int attempts, List<JsonNode> feedback, boolean exhausted) {}

  /** 按稳定评分标识恢复已用额度和对话。 */
  ScoreRepair scoreRepair(String id) throws SQLException {
    try (var sql = ledger.connection().prepareStatement(
        "SELECT dispatched,attempts,feedback,exhausted FROM foreground_score_repair WHERE score_id=?")) {
      sql.setString(1, id);
      try (var rows = sql.executeQuery()) {
        if (!rows.next()) return null;
        var feedback = new ArrayList<JsonNode>();
        Json.parse(rows.getString(3)).forEach(feedback::add);
        return new ScoreRepair(Instant.parse(rows.getString(1)), rows.getInt(2),
            List.copyOf(feedback), rows.getBoolean(4));
      }
    }
  }

  /** 原子记录失败次数和反馈，作废时丢弃原始正文。 */
  void saveScoreRepair(String id, ScoreRepair repair) throws SQLException {
    ledger.update("""
        INSERT INTO foreground_score_repair(score_id,dispatched,attempts,feedback,exhausted)
        VALUES (?,?,?,?,?)
        ON CONFLICT(score_id) DO UPDATE SET attempts=excluded.attempts,
            feedback=excluded.feedback, exhausted=excluded.exhausted
        """, id, repair.dispatched().toString(), repair.attempts(), Json.str(repair.feedback()),
        repair.exhausted() ? 1 : 0);
  }

  /** 在合格评分提交事务中清除该分支的修复记录。 */
  void clearScoreRepair(String id) throws SQLException {
    ledger.update("DELETE FROM foreground_score_repair WHERE score_id=?", id);
  }

  /** 从原始首收时刻统计本目标在最近半小时的独立催办。 */
  int nudgeCount(String event, Instant now) throws SQLException {
    try (var sql = ledger.connection().prepareStatement(
        "SELECT received FROM foreground_nudges WHERE target=?")) {
      sql.setString(1, event);
      try (var rows = sql.executeQuery()) {
        int count = 0;
        while (rows.next()) {
          Instant received = Instant.parse(rows.getString(1));
          if (received.isAfter(now.minusSeconds(1800)) && !received.isAfter(now)) count++;
        }
        return count;
      }
    }
  }

  /** 去重记录关联催办，按需在同一事务内将来源标记为仅附着。 */
  void attach(Task source, List<String> targets, boolean contextOnly) throws SQLException {
    ledger.transaction(() -> attachWithinTransaction(source, targets, contextOnly));
  }

  /** 在当前前台事务中去重保存关联催办和附着状态。 */
  void attachWithinTransaction(Task source, List<String> targets, boolean contextOnly) throws SQLException {
    for (String target : targets) {
      ledger.update("""
          INSERT OR IGNORE INTO foreground_nudges(target,source,received)
          SELECT event_id,?,? FROM foreground
          WHERE event_id=? AND state IN ('PENDING','READY','RUNNING','PAUSED')
          """, source.id(), source.received().toString(), target);
    }
    if (contextOnly) state(source.id(), "ATTACHED");
  }

  /** 保存已核验的模型提取时间，让空闲等待及重启沿用同一业务时刻。 */
  void modelTimes(String event, JsonNode times) throws SQLException {
    ledger.update("UPDATE foreground SET model_times=? WHERE event_id=?", Json.str(times), event);
  }

  /** 在一个事务内保存动作、检查点及其下一步资格。 */
  void commit(Task task, Action action, JsonNode checkpoint, boolean done,
      String stream, long seq, Instant reviewed, JsonNode route) throws SQLException {
    ledger.transaction(() -> {
      Task current = task(task.id());
      if (current.count() != task.count() || !current.state().equals("RUNNING")) return;
      ledger.update("""
          INSERT INTO foreground_actions(action_key,event_id,kind,step,content,citations,dependencies,
              review_stream,review_seq,reviewed_at)
          VALUES (?,?,?,?,?,?,?,?,?,?)
          """, action.key(), task.id(), action.kind(), action.index(), action.content(),
          Json.str(action.citations()), Json.str(action.dependencies()), stream, seq, reviewed.toString());
      ledger.update("""
          UPDATE foreground SET committed_count=?, checkpoint=?, state=? WHERE event_id=?
          """, task.count() + 1, Json.str(checkpoint), done ? "DONE" : "READY", task.id());
      if (route != null) saveRoute(task.id(), route);
    });
  }

  /** 没有专题发布器时，只读本会话已确认且不晚于问题的事实元数据。 */
  AlphaQuestion.Input questionInput(Task task) throws SQLException {
    var allowed = new LinkedHashMap<AlphaEvidence.Ref, AlphaQuestion.Change>();
    boolean undetermined = false;
    try (var query = ledger.connection().prepareStatement("""
        SELECT e.details, length(json_extract(e.request,'$.content')), c.classification, c.fact_spans
        FROM events e LEFT JOIN alpha_classification c USING(event_id)
        WHERE e.chat_type=? AND e.chat_id=? AND e.path='/v2/ingest'
          AND e.state IN ('DURABLE','PENDING')
          AND e.rowid<=(SELECT rowid FROM events WHERE event_id=?)
        ORDER BY e.rowid
        """)) {
      query.setString(1, task.chatType());
      query.setString(2, task.chatId());
      query.setString(3, task.id());
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          String kind = rows.getString(3);
          if (kind == null) {
            undetermined = true;
            continue;
          }
          if (kind.equals("QUESTION") || kind.equals("TASK")) continue;
          var ref = AlphaEvidence.Ref.read(Json.parse(rows.getString(1)));
          var spans = new ArrayList<JsonNode>();
          Json.parse(rows.getString(4)).forEach(spans::add);
          int codepoints = rows.getInt(2);
          allowed.putIfAbsent(ref, new AlphaQuestion.Change(ref, rows.wasNull() ? null : codepoints,
              List.copyOf(spans)));
        }
      }
    }
    return new AlphaQuestion.Input(null, List.copyOf(allowed.values()), Map.copyOf(allowed), undetermined);
  }

  /** 保留问题生命期的增量额度，失败或重启时不能用其他记录挤掉原预留。 */
  AlphaQuestion.DeltaPlan reserveDeltas(String event, List<AlphaQuestion.Change> pending) throws SQLException {
    var reserved = new LinkedHashMap<AlphaEvidence.Ref, Integer>();
    try (var query = ledger.connection().prepareStatement("""
        SELECT record_id, revision, codepoints FROM alpha_question_delta WHERE event_id=?
        """)) {
      query.setString(1, event);
      try (var rows = query.executeQuery()) {
        while (rows.next()) reserved.put(new AlphaEvidence.Ref(rows.getString(1), rows.getLong(2)), rows.getInt(3));
      }
    }
    int remaining = 2048 - reserved.values().stream().mapToInt(Integer::intValue).sum();
    var reads = new LinkedHashMap<AlphaEvidence.Ref, AlphaQuestion.Change>();
    var added = new ArrayList<AlphaQuestion.Change>();
    boolean omitted = false;
    for (var change : pending) {
      var ref = change.ref();
      Integer previous = reserved.get(ref);
      Integer length = change.codepoints();
      if (previous != null) {
        if (!previous.equals(length)) omitted = true;
        else reads.putIfAbsent(ref, change);
        continue;
      }
      if (reserved.size() == 8 || length == null || length <= 0 || length > remaining) {
        omitted = true;
        break;
      }
      reserved.put(ref, length);
      remaining -= length;
      reads.put(ref, change);
      added.add(change);
    }
    if (!added.isEmpty()) ledger.transaction(() -> {
      for (var change : added) ledger.update("""
          INSERT INTO alpha_question_delta(event_id,record_id,revision,codepoints) VALUES (?,?,?,?)
          """, event, change.ref().id(), change.ref().revision(), change.codepoints());
    });
    return new AlphaQuestion.DeltaPlan(List.copyOf(reads.values()), omitted);
  }

  /** 保留最近一次问答路由状态，成功时与出站动作同事务写入。 */
  void saveRoute(String eventId, JsonNode route) throws SQLException {
    ledger.update("""
        INSERT INTO alpha_question_route(event_id, route) VALUES (?, ?)
        ON CONFLICT(event_id) DO UPDATE SET route=excluded.route
        """, eventId, Json.str(route));
  }

  /** 读取已形成答复或可重试的问答路由记录。 */
  JsonNode route(String eventId) throws SQLException {
    try (var query = ledger.connection().prepareStatement(
        "SELECT route FROM alpha_question_route WHERE event_id=?")) {
      query.setString(1, eventId);
      try (var rows = query.executeQuery()) {
        return rows.next() ? Json.parse(rows.getString(1)) : null;
      }
    }
  }

  /** 逐批记录实际给模型使用的受众授权水位及精确来源。 */
  void recordEvidence(Task task, String phase, String stream, AlphaEvidence.Snapshot snapshot,
      java.util.Set<AlphaEvidence.Ref> applicable, Instant now) throws SQLException {
    ledger.transaction(() -> {
      for (var batch : snapshot.batches()) {
        var refs = new java.util.LinkedHashSet<>(batch.refs());
        refs.retainAll(applicable);
        ledger.update("""
            INSERT INTO foreground_evidence(event_id,phase,audience,stream_id,read_seq,through_seq,read_at,refs)
            VALUES (?,?,?,?,?,?,?,?)
            """, task.id(), phase, task.audience(), stream, batch.seq(), snapshot.through(),
            now.toString(), Json.str(AlphaEvidence.json(refs)));
      }
    });
  }

  /** 在同一事务内标记首次交付和原截止时刻。 */
  void attempt(Action action, Instant handed, Instant deadline) throws SQLException {
    ledger.transaction(() -> {
      ledger.update("""
          UPDATE foreground_actions SET delivery='ATTEMPTED' WHERE action_key=? AND delivery='QUEUED'
          """, action.key());
      ledger.update("INSERT INTO foreground_handoffs VALUES (?,?,?)",
          action.key(), handed.toString(), deadline.toString());
    });
  }

  /** 恢复在途期限，旧版在途动作以原 reviewed_at 作为交付时刻。 */
  Map<String, Instant> pendingSendDeadlines(Duration timeout) throws SQLException {
    var deadlines = new LinkedHashMap<String, Instant>();
    try (var query = ledger.connection().createStatement();
         var rows = query.executeQuery("""
             SELECT a.action_key, a.reviewed_at, h.deadline_at FROM foreground_actions a
             LEFT JOIN foreground_handoffs h USING(action_key) WHERE a.delivery='ATTEMPTED'
             """)) {
      while (rows.next()) {
        String deadline = rows.getString(3);
        deadlines.put(rows.getString(1), deadline == null
            ? Instant.parse(rows.getString(2)).plus(timeout) : Instant.parse(deadline));
      }
    }
    return deadlines;
  }

  /** 在一个事务内写入超时终态及唯一错误记录。 */
  void timeout(String key) throws SQLException {
    ledger.transaction(() -> {
      ledger.update("UPDATE foreground_actions SET delivery='FAILED',receipt='SEND_TIMEOUT' WHERE action_key=?", key);
      ledger.update("INSERT INTO foreground_send_errors VALUES (?,'SEND_TIMEOUT')", key);
    });
  }

  /** 区分本地超时与适配器碰巧返回同名错误码的终态。 */
  boolean timedOut(String key) throws SQLException {
    try (var query = ledger.connection().prepareStatement(
        "SELECT 1 FROM foreground_send_errors WHERE action_key=?")) {
      query.setString(1, key);
      try (var rows = query.executeQuery()) { return rows.next(); }
    }
  }

  /** 保存适配器明确的发送失败或成功凭据。 */
  void delivery(Action action, String state, String receipt) throws SQLException {
    ledger.update("UPDATE foreground_actions SET delivery=?,receipt=? WHERE action_key=?",
        state, receipt, action.key());
  }

  /** 判断是否存在尚不能确认结果的本地撤权或来源更正。 */
  boolean pendingInvalidation() throws SQLException {
    try (var sql = ledger.connection().createStatement();
         var rows = sql.executeQuery("""
             SELECT 1 FROM events WHERE state='PENDING'
               AND (path='/v2/corrections' OR path LIKE '/v2/visibility-grants/%/revoke')
             LIMIT 1
             """)) {
      return rows.next();
    }
  }

  /** 读取上次保存的保守冷却剩余时长。 */
  long cooldown() throws SQLException {
    try (var stmt = ledger.connection().createStatement();
         var rows = stmt.executeQuery("SELECT remaining_ns FROM foreground_cooldown WHERE single=1")) {
      return rows.next() ? rows.getLong(1) : 0;
    }
  }

  /** 持久化只在本进程单调时钟上计算的剩余时长。 */
  void cooldown(long remaining) throws SQLException {
    ledger.update("""
        INSERT INTO foreground_cooldown VALUES (1,?)
        ON CONFLICT(single) DO UPDATE SET remaining_ns=excluded.remaining_ns
        """, remaining);
  }

  /** 执行任务查询并还原冻结的原文、属性及进度。 */
  private List<Task> tasks(String query, Object... args) throws SQLException {
    try (var sql = ledger.connection().prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) sql.setObject(i + 1, args[i]);
      try (var rows = sql.executeQuery()) {
        var result = new ArrayList<Task>();
        while (rows.next()) result.add(readTask(rows));
        return result;
      }
    }
  }

  /** 将一行持久任务映射为调度视图。 */
  private static Task readTask(ResultSet row) throws SQLException {
    String checkpoint = row.getString("checkpoint");
    return new Task(row.getString("event_id"), row.getString("chat_type"), row.getString("chat_id"),
        row.getString("reply_id"), Instant.parse(row.getString("first_received_at")),
        AlphaLedger.persistedCommand(row.getString("request")), Json.parse(row.getString("details")),
        row.getString("ingest_state"), Json.parse(row.getString("attention")), Json.parse(row.getString("model_times")),
        row.getString("state"),
        row.getInt("committed_count"), checkpoint == null ? null : Json.parse(checkpoint),
        row.getBoolean("critical_consumed"), row.getString("classification"));
  }

  /** 执行动作查询并还原发送所需的原始内容和元数据。 */
  private List<Action> actions(String query, String... args) throws SQLException {
    try (var sql = ledger.connection().prepareStatement(query)) {
      for (int i = 0; i < args.length; i++) sql.setString(i + 1, args[i]);
      try (var rows = sql.executeQuery()) {
        var result = new ArrayList<Action>();
        while (rows.next()) result.add(new Action(rows.getString("action_key"),
            rows.getString("event_id"), rows.getString("kind"), rows.getInt("step"),
            rows.getString("content"), Json.parse(rows.getString("citations")),
            Json.parse(rows.getString("dependencies")), rows.getString("delivery"),
            rows.getString("receipt")));
        return result;
      }
    }
  }
}
