package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;

final class Ledger implements AutoCloseable {
  final Connection db;

  Ledger(Path directory) throws java.io.IOException, SQLException {
    Files.createDirectories(directory);
    db =
        DriverManager.getConnection(
            "jdbc:sqlite:" + directory.resolve("run.sqlite").toAbsolutePath());
    try (Statement s = db.createStatement()) {
      s.execute("PRAGMA journal_mode=WAL");
      s.execute("PRAGMA foreign_keys=ON");
      s.execute(
          "CREATE TABLE IF NOT EXISTS focus(single INTEGER PRIMARY KEY CHECK(single=1), event TEXT,"
              + " epoch INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO focus VALUES(1,NULL,0)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS events(id TEXT PRIMARY KEY, payload TEXT NOT NULL, state TEXT"
              + " NOT NULL, score TEXT, checkpoint TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS actions(event TEXT REFERENCES events(id), key TEXT, kind"
              + " TEXT, value TEXT, elapsed INTEGER, at TEXT, epoch INTEGER, PRIMARY"
              + " KEY(event,key))");
      s.execute(
          "CREATE TABLE IF NOT EXISTS trace(seq INTEGER PRIMARY KEY, at TEXT, elapsed INTEGER, kind"
              + " TEXT, event TEXT, data TEXT)");
      s.execute(
          "CREATE TABLE IF NOT EXISTS nudges(task TEXT REFERENCES events(id), source TEXT"
              + " REFERENCES events(id), received TEXT NOT NULL, PRIMARY KEY(task,source))");
    } catch (SQLException failure) {
      try { db.close(); }
      catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
      throw failure;
    }
  }

  private int sql(String statement, Object... args) throws SQLException {
    try (var p = db.prepareStatement(statement)) {
      for (int i = 0; i < args.length; i++) p.setObject(i + 1, args[i]);
      return p.executeUpdate();
    }
  }

  private void write(String statement, Object... args) {
    try {
      sql(statement, args);
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  void add(Task t) {
    write("INSERT INTO events VALUES(?,?,?,NULL,NULL)", t.event.id(), str(t.event), t.state.name());
  }

  void save(Task t) {
    write(
        "UPDATE events SET state=?,score=? WHERE id=?", t.state.name(), str(t.score), t.event.id());
  }

  void saveScores(Map<Task, Score> scores, Map<Task, State> states) {
    try {
      db.setAutoCommit(false);
      try {
        for (var row : scores.entrySet()) {
          Task task = row.getKey();
          sql("UPDATE events SET state=?,score=? WHERE id=?", states.get(task).name(),
              str(row.getValue()), task.event.id());
        }
        db.commit();
      } catch (Exception ex) {
        db.rollback();
        throw ex;
      } finally {
        db.setAutoCommit(true);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  void focus(String event, long epoch) {
    write("UPDATE focus SET event=?,epoch=? WHERE single=1", event, epoch);
  }

  boolean addNudge(String task, Event source) {
    try {
      return sql(
              "INSERT INTO nudges(task,source,received) VALUES(?,?,?) ON CONFLICT(task,source) DO"
                  + " NOTHING",
              task,
              source.id(),
              source.receivedAt().toString())
          == 1;
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  void log(Trace entry) {
    write(
        "INSERT INTO trace VALUES(?,?,?,?,?,?)",
        entry.seq(),
        entry.at().toString(),
        entry.elapsedMs(),
        entry.kind(),
        entry.eventId(),
        str(entry.data()));
  }

  enum Result {
    COMMITTED,
    STALE,
    DUPLICATE
  }

  Result commit(Action a, Checkpoint cp, State state) {
    try {
      db.setAutoCommit(false);
      try {
        int owner =
            sql(
                "UPDATE focus SET epoch=epoch WHERE single=1 AND event=? AND epoch=?",
                a.eventId(),
                a.epoch());
        if (owner == 0) {
          db.rollback();
          return Result.STALE;
        }
        int added =
            sql(
                "INSERT INTO actions VALUES(?,?,?,?,?,?,?) ON CONFLICT(event,key) DO NOTHING",
                a.eventId(),
                a.key(),
                a.kind(),
                a.value(),
                a.elapsedMs(),
                a.at().toString(),
                a.epoch());
        if (added == 0) {
          db.rollback();
          return Result.DUPLICATE;
        }
        sql(
            "UPDATE events SET state=?,checkpoint=? WHERE id=?",
            state.name(),
            str(cp),
            a.eventId());
        db.commit();
        return Result.COMMITTED;
      } catch (Exception e) {
        db.rollback();
        throw e;
      } finally {
        db.setAutoCommit(true);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  List<Action> actions() {
    var list = new ArrayList<Action>();
    try (var s = db.createStatement();
        var r = s.executeQuery("SELECT * FROM actions ORDER BY rowid")) {
      while (r.next())
        list.add(
            new Action(
                r.getString("event"),
                r.getString("key"),
                r.getString("kind"),
                r.getString("value"),
                r.getLong("elapsed"),
                Instant.parse(r.getString("at")),
                r.getLong("epoch")));
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    return list;
  }

  void restore(Task task) {
    try (var stmt = db.prepareStatement("SELECT checkpoint FROM events WHERE id=?")) {
      stmt.setString(1, task.event.id());
      try (var row = stmt.executeQuery()) {
        if (!row.next()) throw new IllegalStateException("恢复对象不存在");
        String saved = row.getString(1);
        task.checkpoint = saved == null ? null : as(parse(saved), Checkpoint.class);
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
    task.actions.clear();
    for (Action action : actions())
      if (action.eventId().equals(task.event.id())) task.actions.add(action);
    try (var stmt = db.prepareStatement("SELECT source,received FROM nudges WHERE task=?")) {
      stmt.setString(1, task.event.id());
      try (var rows = stmt.executeQuery()) {
        task.nudges.clear();
        while (rows.next()) task.nudges.put(rows.getString(1), Instant.parse(rows.getString(2)));
      }
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }

  public void close() {
    try {
      db.close();
    } catch (SQLException e) {
      throw new IllegalStateException(e);
    }
  }
}
