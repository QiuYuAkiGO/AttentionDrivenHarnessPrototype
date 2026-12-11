package dev.attention;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

/** Alpha 的 SQLite 账本，保存 Memory 身份绑定、冻结命令、重试状态和持久回执。 */
final class AlphaLedger implements AutoCloseable {
  static final String INGEST = "/v2/ingest";

  /** 本地目录绑定的角色、写入源、渠道账号及 Memory 流，包含首次绑定时的序号水位。 */
  record Binding(String character, String source, String account, String stream, long head) {
    /** 核对重启时的配置是否仍由原角色、写入源和渠道账号持有。 */
    void checkConfig(AlphaConfig config) {
      if (!character.equals(config.character())) throw mismatch("characterId");
      if (!source.equals(config.source())) throw mismatch("sourceInstance");
      if (!account.equals(config.account())) throw mismatch("accountId");
    }

    /** 核对当前握手的 Memory 流是否与账本已绑定的流一致。 */
    void checkStream(String current) {
      if (!stream.equals(current)) throw mismatch("stream_id");
    }

    /** 为不匹配的身份字段生成终止错误。 */
    private static AlphaSession.Fatal mismatch(String field) {
      return new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", field);
    }
  }

  /**
   * 读取冻结请求并转换旧角色，保留账本及其余载荷用于重投对账。
   * @param stored 本地账本保存的请求 JSON
   * @return 可比较和发送的请求副本
   */
  static ObjectNode persistedCommand(String stored) {
    var command = (ObjectNode) Json.parse(stored);
    var context = (ObjectNode) command.get("context");
    String role = context.path("role").asText();
    // 旧角色只在本地持久载荷中兼容，保留首次冻结的业务字段。
    if (role.equals("ROUTER") || role.equals("ORCHESTRATOR")) context.put("role", "MASTER");
    return command;
  }

  /** 从账本读取的原文入账记录，包含冻结的 HTTP 请求和当前投递结果。 */
  record Entry(String key, String chatType, String chatId, String replyId, String path,
      String request, String state, JsonNode details, boolean conflictSeen, boolean sent, int retries) {
    /**
     * 判断重投是否与首次接受的原消息和原始回复关系一致。
     * @param event 本次通过准入的入站消息
     * @param command 由本次消息生成的请求，尚未附加持久回复引用
     */
    boolean matches(AlphaEvent event, ObjectNode command) {
      var original = persistedCommand(request);
      // 回复当时是否已经持久化只影响冻结请求，重投只比较原始回复关系。
      original.remove("reply_to");
      return Objects.equals(replyId, event.replyId()) && original.equals(command);
    }

    /** 使用已保存的状态和回执生成指定 CLI 操作的结果。 */
    JsonNode result(String op) {
      var result = AlphaSession.result(op, key, state);
      result.setAll((ObjectNode) details);
      if (op.equals("status") && conflictSeen) result.put("conflict_seen", true);
      return result;
    }
  }

  private final Connection db;

  /** 打开已持有目录锁的本地 SQLite 账本并初始化持久化表。 */
  static AlphaLedger open(Path directory) throws SQLException {
    Connection db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("alpha.sqlite"));
    try {
      executeScript(db, "/sql/alpha-ledger-init.sql");
      executeScript(db, "/sql/alpha-foreground-init.sql");
      executeScript(db, "/sql/alpha-classification-init.sql");
      executeScript(db, "/sql/alpha-dreaming-init.sql");
      return new AlphaLedger(db);
    } catch (SQLException e) {
      try { db.close(); } catch (SQLException close) { e.addSuppressed(close); }
      throw e;
    }
  }

  /**
   * 从 JAR 的类路径读取并执行 UTF-8 初始化脚本。
   * @param db 当前账本连接
   * @param resource SQL 脚本的绝对类路径
   * @throws SQLException 脚本无法读取或执行时
   */
  private static void executeScript(Connection db, String resource) throws SQLException {
    try (var input = AlphaLedger.class.getResourceAsStream(resource);
         var statement = db.createStatement()) {
      if (input == null) throw new IOException("缺少 SQL 资源 " + resource);
      // SQLite JDBC 的 executeUpdate 会将完整脚本交给 SQLite 按顺序执行。
      statement.executeUpdate(new String(input.readAllBytes(), UTF_8));
    } catch (IOException | SQLException e) {
      throw new SQLException("账本初始化脚本失败 " + resource, e);
    }
  }

  /** 接管已初始化的 SQLite 连接，关闭账本时一并释放连接。 */
  private AlphaLedger(Connection db) { this.db = db; }

  /** 读取已有的本地身份绑定，首次启动尚未绑定时返回 {@code null}。 */
  Binding binding() throws SQLException {
    try (var statement = db.createStatement();
         var rows = statement.executeQuery("SELECT * FROM binding WHERE singleton=1")) {
      return rows.next() ? new Binding(rows.getString("character"), rows.getString("source"),
          rows.getString("account"), rows.getString("stream"), rows.getLong("initial_head")) : null;
    }
  }

  /** 保存首轮握手确认的源和流身份及其起始水位。 */
  void bind(Binding binding) throws SQLException {
    update("INSERT INTO binding VALUES (1, ?, ?, ?, ?, ?)", binding.character(), binding.source(),
        binding.account(), binding.stream(), binding.head());
  }

  /** 按稳定事件键读取账本记录，找不到时返回 {@code null}。 */
  Entry find(String key) throws SQLException {
    try (var statement = db.prepareStatement("SELECT * FROM events WHERE event_id=?")) {
      statement.setString(1, key);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? read(rows) : null;
      }
    }
  }

  /** 在一次 SQLite 写入中保存原始回复关系、首收时间与冻结的 HTTP 请求。 */
  void insert(String key, AlphaEvent event, ObjectNode command, ObjectNode attention) throws SQLException {
    insert(key, event, command, attention, () -> {});
  }

  /** 与首接受同事务登记受众入站行，消除账本已落盘而队列缺行的崩溃窗口。 */
  void insert(String key, AlphaEvent event, ObjectNode command, ObjectNode attention, Writes registration)
      throws SQLException {
    transaction(() -> {
      update("""
        INSERT INTO events (event_id,chat_type,chat_id,reply_id,first_received_at,path,request)
        VALUES (?,?,?,?,?,?,?)
        """, key, event.chatType(), event.chatId(), event.replyId(),
        event.received().toString(), INGEST, Json.str(command));
      update("INSERT INTO foreground(event_id, attention) VALUES (?,?)", key, Json.str(attention));
      recordInbound(key, event.received());
      registration.run();
    });
  }

  /** 在同一写入中冻结控制命令及其本地受理状态。 */
  void insert(AlphaControl control) throws SQLException {
    insert(control, () -> {});
  }

  /** 与首接受同事务登记控制命令影响的受众入站行。 */
  void insert(AlphaControl control, Writes registration) throws SQLException {
    var event = control.event();
    String state = control.refusal() == null ? "PENDING" : "REFUSED";
    var details = control.refusal() == null ? Json.obj() : Json.obj("code", control.refusal());
    transaction(() -> {
      update("""
          INSERT INTO events (event_id,chat_type,chat_id,first_received_at,path,request,state,details)
          VALUES (?,?,?,?,?,?,?,?)
          """, control.key(), event.chatType(), event.chatId(), event.received().toString(),
          control.path(), Json.str(control.request()), state, Json.str(details));
      update("INSERT INTO control_identity VALUES (?,?)", control.key(), event.occurred().toString());
      recordInbound(control.key(), event.received());
      registration.run();
    });
  }

  /**
   * 在首次接受入站帧时登记其全局顺序，重复投递保留原序号。
   * @param key 稳定事件键
   * @param received 适配器接收时间
   * @return 该事件首次接受的全局自增序号
   */
  long recordInbound(String key, java.time.Instant received) throws SQLException {
    update("INSERT OR IGNORE INTO alpha_inbound(event_key, received_at) VALUES (?,?)",
        key, received.toString());
    try (var statement = db.prepareStatement(
        "SELECT global_seq FROM alpha_inbound WHERE event_key=?")) {
      statement.setString(1, key);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) throw new SQLException("inbound");
        return rows.getLong(1);
      }
    }
  }

  /** 读取首次接受入站顺序，尚未登记时返回 {@code null}。 */
  Long inboundSeq(String key) throws SQLException {
    try (var statement = db.prepareStatement(
        "SELECT global_seq FROM alpha_inbound WHERE event_key=?")) {
      statement.setString(1, key);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getLong(1) : null;
      }
    }
  }

  /** 以 insert-if-absent 保存 3A/3B 共用的稳定归类标签。 */
  void classify(String eventId, String classification, String factSpans) throws SQLException {
    update("""
        INSERT OR IGNORE INTO alpha_classification(event_id, classification, fact_spans)
        VALUES (?,?,?)
        """, eventId, classification, factSpans);
  }

  /** 读取已确认的归类标签，尚未归类时返回 {@code null}。 */
  String classification(String eventId) throws SQLException {
    try (var statement = db.prepareStatement(
        "SELECT classification FROM alpha_classification WHERE event_id=?")) {
      statement.setString(1, eventId);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    }
  }

  /** 比较控制事件来源时间，保留接收时间随重投变化的契约。 */
  boolean matchesControlTime(AlphaControl control) throws SQLException {
    try (var statement = db.prepareStatement("SELECT occurred_at FROM control_identity WHERE event_id=?")) {
      statement.setString(1, control.key());
      try (var rows = statement.executeQuery()) {
        return rows.next() && rows.getString(1).equals(control.event().occurred().toString());
      }
    }
  }

  /** 在首次投递前持久记录写入尝试，供崩溃后判断回执归属。 */
  void markSent(String key) throws SQLException {
    update("UPDATE events SET sent=1 WHERE event_id=?", key);
  }

  /** 标记曾收到同键异内容的重投，保留首次命令及其状态。 */
  void markConflict(String key) throws SQLException {
    update("UPDATE events SET conflict_seen=1 WHERE event_id=?", key);
  }

  /** 原子保存最终状态和相应回执或拒绝详情。 */
  void complete(String key, String state, ObjectNode details) throws SQLException {
    complete(key, state, details, () -> {});
  }

  /** 与 DURABLE 回执同事务登记受众事实，避免已持久却无登记。 */
  void complete(String key, String state, ObjectNode details, Writes registration) throws SQLException {
    transaction(() -> {
      // DURABLE 同时是后续阶段的就绪标记，须与回执一起落账。
      update("UPDATE events SET state=?, details=? WHERE event_id=?", state, Json.str(details), key);
      registration.run();
    });
  }

  /** 启动校验通过后重置待写项的退避时间，使其可立即参加对账。 */
  void resetPendingSchedule() throws SQLException {
    executeScript(db, "/sql/alpha-ledger-reset-pending.sql");
    executeScript(db, "/sql/alpha-foreground-recover.sql");
  }

  /** 保存待写项的有界指数退避，让其他已就绪事件可以先处理。 */
  void defer(Entry entry) throws SQLException {
    int count = Math.min(entry.retries() + 1, 6);
    long delay = 100L << count;
    update("UPDATE events SET retries=?, retry_at=? WHERE event_id=?",
        count, System.currentTimeMillis() + delay, entry.key());
  }

  /** 按就绪时间选取仍在当前白名单内的待对账记录，无记录时返回 {@code null}。 */
  Entry nextPending(AlphaConfig config) throws SQLException {
    try (var statement = db.prepareStatement("""
        SELECT * FROM events WHERE state='PENDING' AND retry_at<=? ORDER BY retry_at,rowid
        """)) {
      statement.setLong(1, System.currentTimeMillis());
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          if (!config.allows(rows.getString("chat_type"), rows.getString("chat_id"))) continue;
          // 撤下渠道凭据后暂停恢复授撤权，普通入账仍可继续。
          if (config.grantToken() == null && rows.getString("path").startsWith(AlphaControl.GRANTS)) continue;
          return read(rows);
        }
        return null;
      }
    }
  }

  /** 将当前 SQLite 结果行还原成供流程处理的账本记录。 */
  private static Entry read(ResultSet row) throws SQLException {
    return new Entry(row.getString("event_id"), row.getString("chat_type"), row.getString("chat_id"),
        row.getString("reply_id"), row.getString("path"), row.getString("request"),
        row.getString("state"), Json.parse(row.getString("details")), row.getBoolean("conflict_seen"),
        row.getBoolean("sent"), row.getInt("retries"));
  }

  /** 绑定 SQL 参数并执行一条原子账本写入。 */
  void update(String query, Object... values) throws SQLException {
    try (var statement = db.prepareStatement(query)) {
      for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
      statement.executeUpdate();
    }
  }

  /** 已持有目录锁的单线程账本事务中的一组写入。 */
  @FunctionalInterface
  interface Writes {
    /** 执行事务中的写入。 */
    void run() throws SQLException;
  }

  /** 将业务操作涉及的全部写入事务化。 */
  void transaction(Writes writes) throws SQLException {
    db.setAutoCommit(false);
    try {
      writes.run();
      db.commit();
    } catch (SQLException | RuntimeException e) {
      try { db.rollback(); } catch (SQLException rollback) { e.addSuppressed(rollback); }
      throw e;
    } finally {
      db.setAutoCommit(true);
    }
  }

  /** 返回同一事务连接，供单线程前台账本读取。 */
  Connection connection() { return db; }

  /** 关闭 SQLite 连接，释放账本持有的数据库资源。 */
  @Override public void close() throws SQLException { db.close(); }
}
