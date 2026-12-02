package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class EngineTest {
  @TempDir Path dir;
  Gate gate;
  Engine engine;

  static class Gate implements ModelDriver {
    record Open(
        ObjectNode body, Consumer<String> chunk, Consumer<Reply> done, Consumer<String> failed) {
      void score(int i, int u) {
        done.accept(new Reply(str(new Score(i, u, "score", Times.EMPTY)), null));
      }

      void step(String id, int index, String value) {
        done.accept(
            new Reply(
                str(new Step(id, "append", index, value, new Checkpoint("ok", "pending", "next"))),
                null));
      }

      void message(String id) {
        done.accept(
            new Reply(
                str(new Step(id, "notify", 0, "消息", new Checkpoint("ok", "", "done"))), null));
      }
    }

    List<Open> scores = new ArrayList<>(), work = new ArrayList<>();
    int cancelled;

    public Call request(
        boolean stream,
        ObjectNode body,
        Consumer<String> chunk,
        Consumer<Reply> done,
        Consumer<String> failed) {
      (stream ? work : scores).add(new Open(body, chunk, done, failed));
      return () -> cancelled++;
    }
  }

  @BeforeEach
  void init() throws Exception {
    gate = new Gate();
    engine =
        new Engine(
            Config.load("mock", null),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir),
            gate);
  }

  @AfterEach
  void stop() {
    engine.close();
  }

  void add(ObjectNode event) {
    engine.arrive(Scenes.materialize(event, engine.now()));
  }

  @Test
  void marginMustPersistForFiveHundredMillisecondsAndTiesHoldFocus() {
    add(Scenes.list("a", "A", "B"));
    gate.scores.getFirst().score(40, 40);
    add(Scenes.event("b", "task", "备选"));
    gate.scores.getLast().score(49, 49);
    engine.tick(2000);
    assertEquals("a", engine.state().get("focus").asText());
    add(Scenes.event("c", "task", "另一事项"));
    gate.scores.getLast().score(50, 50);
    engine.tick(499);
    assertEquals("a", engine.state().get("focus").asText());
    engine.tick(1);
    assertEquals("c", engine.state().get("focus").asText());
    add(Scenes.event("d", "task", "同分"));
    gate.scores.getLast().score(50, 50);
    engine.tick(1000);
    assertEquals("c", engine.state().get("focus").asText());
  }

  @Test
  void staleStreamingResponseCannotCommitAndResumeUsesDurableCheckpoint() {
    add(Scenes.list("a", "first", "second"));
    gate.scores.getFirst().score(40, 40);
    gate.work.getFirst().step("a", 0, "first");
    var interrupted = gate.work.getLast();
    interrupted.chunk.accept("半成品");
    add(Scenes.event("b", "task", "紧急"));
    gate.scores.getLast().score(65, 65);
    assertEquals("b", engine.state().get("focus").asText());
    assertEquals(1, gate.cancelled);
    interrupted.step("a", 1, "second");
    assertEquals(1, engine.ledger.actions().size());
    engine.tasks.get("a").checkpoint = null;
    engine.tasks.get("a").actions.clear();
    gate.work.getLast().message("b");
    var input = Requests.input(gate.work.getLast().body());
    assertEquals("ok", input.at("/checkpoint/completed").asText());
    assertEquals("first", input.at("/committed/0/value").asText());
    gate.work.getLast().step("a", 1, "second");
    assertEquals(
        List.of("first", "消息", "second"),
        engine.ledger.actions().stream().map(Action::value).toList());
    assertTrue(engine.settled());
  }

  @Test
  void staleRescoreAndDuplicateDeliveryDoNotTriggerAnotherPass() {
    Event one = Scenes.materialize(Scenes.event("a", "task", "取钥匙"), engine.now());
    engine.arrive(one);
    gate.scores.getFirst().score(30, 30);
    engine.arrive(one);
    assertEquals(1, gate.scores.size());
    add(Scenes.event("b", "task", "补充一").put("replyTo", "a"));
    var old = gate.scores.getLast();
    add(Scenes.event("c", "task", "补充二").put("replyTo", "a"));
    gate.scores.getLast().score(80, 80);
    old.score(35, 35);
    assertEquals(80, engine.tasks.get("a").score.importance());
    assertEquals(5, gate.scores.size());
    assertTrue(engine.after(0).stream().anyMatch(t -> t.kind().equals("stale_score")));
  }

  @Test
  void atomicCommitRejectsStaleOwnersDuplicatesAndRollsBackOnCheckpointFailure() throws Exception {
    add(Scenes.event("x", "message", "测试"));
    Ledger ledger = engine.ledger;
    ledger.focus("x", 2);
    var cp = new Checkpoint("ok", "", "done");
    var a = new Action("x", "message", "notify", "ok", 3, Scenes.BASE, 2);
    assertEquals(
        Ledger.Result.STALE,
        ledger.commit(
            new Action("x", "message", "notify", "bad", 3, Scenes.BASE, 1), cp, State.DONE));
    try (var s = ledger.db.createStatement()) {
      s.execute(
          "CREATE TRIGGER break_checkpoint BEFORE UPDATE OF checkpoint ON events BEGIN SELECT"
              + " RAISE(ABORT,'fault'); END");
    }
    assertThrows(IllegalStateException.class, () -> ledger.commit(a, cp, State.DONE));
    assertTrue(ledger.actions().isEmpty());
    try (var s = ledger.db.createStatement()) {
      s.execute("DROP TRIGGER break_checkpoint");
    }
    assertEquals(Ledger.Result.COMMITTED, ledger.commit(a, cp, State.DONE));
    assertEquals(Ledger.Result.DUPLICATE, ledger.commit(a, cp, State.DONE));
    assertEquals(1, ledger.actions().size());
  }

  @Test
  void repeatedClockAdvanceDoesNotCallScorerOrCompoundTimeOffsets() {
    add(Scenes.times(Scenes.event("x", "task", "交接"), null, 600000L, null, 600000L));
    gate.scores.getFirst().score(20, 30);
    engine.jump(300000);
    var p = engine.tasks.get("x").points(engine.now());
    assertEquals(60, p.importance());
    assertEquals(65, p.urgency());
    engine.tick(0);
    assertEquals(p, engine.tasks.get("x").points(engine.now()));
    assertEquals(1, gate.scores.size());
  }

  @Test
  void relativeFactsUseOriginalInstantEvenWhenAnAbsoluteGuessHasTheWrongTimezone() {
    Event request =
        Scenes.materialize(Scenes.event("r", "reminder", "两小时后出门，提前三分钟提醒"), Scenes.BASE);
    var raw =
        obj(
            "importance",
            82,
            "urgency",
            70,
            "reason",
            "预约",
            "times",
            obj("notBefore", "2026-11-30T18:57:00Z", "deadline", "2026-11-30T19:00:00Z"),
            "relative",
            obj(
                "after",
                obj("value", 2, "unit", "hour"),
                "lead",
                obj("value", 3, "unit", "minute")));
    var times = Requests.score(str(raw), request).times();
    assertEquals(Scenes.BASE.plusSeconds(7200), times.deadline());
    assertEquals(Scenes.BASE.plusSeconds(7020), times.notBefore());
    assertEquals(Scenes.BASE, new Times(Scenes.BASE, null, null, null).fill(times).notBefore());
    raw.set("relative", obj("after", obj("value", -2, "unit", "minute")));
    assertThrows(IllegalArgumentException.class, () -> Requests.score(str(raw), request));
  }

  @Test
  void wrongOwnerActionNeverEntersMailbox() {
    add(Scenes.event("x", "message", "测试"));
    gate.scores.getFirst().score(30, 30);
    gate.work.getFirst().message("another");
    assertTrue(engine.ledger.actions().isEmpty());
    assertEquals(State.FAILED, engine.tasks.get("x").state);
  }

  @Test
  void capacityFailureLeavesFullSnapshotInAuditAndDoesNotSendPartialQueue() throws Exception {
    engine.close();
    var c = Config.load("mock", null);
    try (var e =
        new Engine(
            new Config("mock", c.scorer(), c.executor(), 1),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("tiny")),
            gate)) {
      e.arrive(Scenes.materialize(Scenes.event("x", "message", "x"), e.now()));
      assertEquals(State.FAILED, e.tasks.get("x").state);
      assertTrue(gate.scores.isEmpty());
      assertTrue(
          e.trace.stream()
              .anyMatch(t -> t.kind().equals("score_error") && t.data().toString().contains("容量")));
    }
  }
}
