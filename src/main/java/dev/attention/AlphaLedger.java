package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;

final class AlphaLedger implements AutoCloseable {
  static final String INGEST = "/v2/ingest";

  record Binding(String character, String source, String account, String stream, long head) {
    void checkConfig(AlphaConfig config) {
      if (!character.equals(config.character())) throw mismatch("characterId");
      if (!source.equals(config.source())) throw mismatch("sourceInstance");
      if (!account.equals(config.account())) throw mismatch("accountId");
    }

    void checkStream(String current) {
      if (!stream.equals(current)) throw mismatch("stream_id");
    }

    private static AlphaSession.Fatal mismatch(String field) {
      return new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", field);
    }
  }

  record Entry(String key, String chatType, String chatId, String replyId, String path,
      String request, String state, JsonNode details, boolean conflictSeen, boolean sent, int retries) {
    boolean matches(AlphaEvent event, ObjectNode command) {
      var original = (ObjectNode) Json.parse(request);
      original.remove("reply_to");
      return Objects.equals(replyId, event.replyId()) && original.equals(command);
    }

    JsonNode result(String op) {
      var result = AlphaSession.result(op, key, state);
      result.setAll((ObjectNode) details);
      if (op.equals("status") && conflictSeen) result.put("conflict_seen", true);
      return result;
    }
  }

  private final Connection db;

  static AlphaLedger open(Path directory) throws SQLException {
    Connection db = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("alpha.sqlite"));
    try (var sql = db.createStatement()) {
      sql.execute("PRAGMA journal_mode=WAL");
      sql.execute("PRAGMA synchronous=FULL");
      sql.execute("""
          CREATE TABLE IF NOT EXISTS binding (
            singleton INTEGER PRIMARY KEY CHECK (singleton=1),
            character TEXT NOT NULL, source TEXT NOT NULL, account TEXT NOT NULL,
            stream TEXT NOT NULL, initial_head INTEGER NOT NULL
          )
          """);
      // DURABLE is also the ready work item. Updating it and its receipt in one write
      // leaves exactly one item for the next stage, even after a crash.
      sql.execute("""
          CREATE TABLE IF NOT EXISTS events (
            event_id TEXT NOT NULL UNIQUE, chat_type TEXT NOT NULL, chat_id TEXT NOT NULL,
            reply_id TEXT, first_received_at TEXT NOT NULL, path TEXT NOT NULL, request TEXT NOT NULL,
            state TEXT NOT NULL DEFAULT 'PENDING', details TEXT NOT NULL DEFAULT '{}',
            conflict_seen INTEGER NOT NULL DEFAULT 0, sent INTEGER NOT NULL DEFAULT 0,
            retries INTEGER NOT NULL DEFAULT 0, retry_at INTEGER NOT NULL DEFAULT 0
          )
          """);
      sql.execute("CREATE INDEX IF NOT EXISTS events_retry ON events(state, retry_at)");
      return new AlphaLedger(db);
    } catch (SQLException e) {
      try { db.close(); } catch (SQLException close) { e.addSuppressed(close); }
      throw e;
    }
  }

  private AlphaLedger(Connection db) { this.db = db; }

  Binding binding() throws SQLException {
    try (var statement = db.createStatement();
         var rows = statement.executeQuery("SELECT * FROM binding WHERE singleton=1")) {
      return rows.next() ? new Binding(rows.getString("character"), rows.getString("source"),
          rows.getString("account"), rows.getString("stream"), rows.getLong("initial_head")) : null;
    }
  }

  void bind(Binding binding) throws SQLException {
    update("INSERT INTO binding VALUES (1, ?, ?, ?, ?, ?)", binding.character(), binding.source(),
        binding.account(), binding.stream(), binding.head());
  }

  Entry find(String key) throws SQLException {
    try (var statement = db.prepareStatement("SELECT * FROM events WHERE event_id=?")) {
      statement.setString(1, key);
      try (var rows = statement.executeQuery()) {
        return rows.next() ? read(rows) : null;
      }
    }
  }

  void insert(String key, AlphaEvent event, ObjectNode command) throws SQLException {
    update("""
        INSERT INTO events (event_id,chat_type,chat_id,reply_id,first_received_at,path,request)
        VALUES (?,?,?,?,?,?,?)
        """, key, event.chatType(), event.chatId(), event.replyId(),
        event.received().toString(), INGEST, Json.str(command));
  }

  void markSent(String key) throws SQLException {
    update("UPDATE events SET sent=1 WHERE event_id=?", key);
  }

  void markConflict(String key) throws SQLException {
    update("UPDATE events SET conflict_seen=1 WHERE event_id=?", key);
  }

  void complete(String key, String state, ObjectNode details) throws SQLException {
    update("UPDATE events SET state=?, details=? WHERE event_id=?", state, Json.str(details), key);
  }

  void resetPendingSchedule() throws SQLException {
    update("UPDATE events SET retries=0, retry_at=0 WHERE state='PENDING'");
  }

  void defer(Entry entry) throws SQLException {
    int count = Math.min(entry.retries() + 1, 6);
    long delay = 100L << count;
    update("UPDATE events SET retries=?, retry_at=? WHERE event_id=?",
        count, System.currentTimeMillis() + delay, entry.key());
  }

  Entry nextPending(AlphaConfig config) throws SQLException {
    try (var statement = db.prepareStatement("""
        SELECT * FROM events WHERE state='PENDING' AND retry_at<=? ORDER BY retry_at,rowid
        """)) {
      statement.setLong(1, System.currentTimeMillis());
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          if (config.allows(rows.getString("chat_type"), rows.getString("chat_id"))) return read(rows);
        }
        return null;
      }
    }
  }

  private static Entry read(ResultSet row) throws SQLException {
    return new Entry(row.getString("event_id"), row.getString("chat_type"), row.getString("chat_id"),
        row.getString("reply_id"), row.getString("path"), row.getString("request"),
        row.getString("state"), Json.parse(row.getString("details")), row.getBoolean("conflict_seen"),
        row.getBoolean("sent"), row.getInt("retries"));
  }

  private void update(String query, Object... values) throws SQLException {
    try (var statement = db.prepareStatement(query)) {
      for (int i = 0; i < values.length; i++) statement.setObject(i + 1, values[i]);
      statement.executeUpdate();
    }
  }

  @Override public void close() throws SQLException { db.close(); }
}
