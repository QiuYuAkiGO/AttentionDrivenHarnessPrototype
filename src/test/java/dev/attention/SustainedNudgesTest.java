package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SustainedNudgesTest {
  @TempDir Path dir;

  private static Mode boundaryMode() {
    return Arrays.stream(Mode.values())
        .filter(m -> m != Mode.INTERRUPT)
        .findFirst()
        .orElseThrow();
  }

  private static Engine newEngine(Path ledgerDir, Mode mode, EngineTest.Gate gate)
      throws Exception {
    return new Engine(
        Config.load("mock", null, "production"),
        mode,
        Scenes.GENERAL,
        Scenes.BASE,
        new Ledger(ledgerDir),
        gate);
  }

  private static void add(Engine engine, ObjectNode event) {
    engine.arrive(Scenes.materialize(event, engine.now()));
  }

  private static void nudge(Engine engine, String id, String targetId, String text) {
    add(engine, Scenes.event(id, "nudge", text).put("replyTo", targetId));
  }

  private static List<String> preemptReasons(Engine engine) {
    return engine.trace.stream()
        .filter(t -> "preempt".equals(t.kind()))
        .map(t -> t.data().path("reason").asText())
        .toList();
  }

  @Test
  void sustainedNudgesPreemptMidGenerationInInterruptMode() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("interrupt"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);
      var inFlight = gate.work.getLast();
      inFlight.chunk().accept("半成品");

      add(engine, Scenes.event("b", "task", "核对对账单"));
      gate.scores.getLast().score(36, 60);
      assertEquals("a", engine.state().get("focus").asText());

      nudge(engine, "n1", "b", "第一次催促");
      var p1 = engine.tasks.get("b").points(engine.now());
      assertEquals(1, p1.nudgeCount());
      assertEquals(4, p1.nudgeBonus());
      assertEquals(40, p1.importance());
      assertEquals(60, p1.urgency());
      assertEquals("a", engine.state().get("focus").asText());

      engine.jump(120_000);
      nudge(engine, "n2", "b", "两分钟后再次催促");
      var p2 = engine.tasks.get("b").points(engine.now());
      assertEquals(2, p2.nudgeCount());
      assertEquals(28, p2.nudgeBonus());
      assertEquals(64, p2.importance());
      assertEquals(60, p2.urgency());

      engine.tick(1);
      assertEquals("b", engine.state().get("focus").asText());
      assertEquals(1, gate.cancelled);
      assertEquals(List.of("sustained_nudges"), preemptReasons(engine));
    }
  }

  @Test
  void sustainedNudgesWaitForStepBoundaryInBoundaryMode() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("boundary"), boundaryMode(), gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);
      var step0 = gate.work.getFirst();

      add(engine, Scenes.event("b", "task", "紧急审批"));
      gate.scores.getLast().score(36, 60);

      nudge(engine, "n1", "b", "第一次催促");
      engine.jump(120_000);
      nudge(engine, "n2", "b", "第二次催促");
      engine.tick(1);

      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertTrue(preemptReasons(engine).isEmpty());

      step0.step("a", 0, "step1");
      assertEquals("b", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertEquals(List.of("sustained_nudges"), preemptReasons(engine));
    }
  }

  @Test
  void burstNudgesCannotTriggerEarlyAndFallBackToNormalDebounce() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("burst-wait"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);
      add(engine, Scenes.event("b", "task", "普通事项"));
      gate.scores.getLast().score(36, 60);

      nudge(engine, "n1", "b", "连发一");
      engine.tick(1_000);
      nudge(engine, "n2", "b", "连发二");

      engine.tick(118_000);
      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertTrue(preemptReasons(engine).isEmpty());

      engine.tick(2_000);
      assertEquals("b", engine.state().get("focus").asText());
      var reasons = preemptReasons(engine);
      assertFalse(reasons.isEmpty());
      assertFalse(reasons.contains("sustained_nudges"));
    }
  }

  @Test
  void clockJumpAfterBurstNudgesCannotFakeSustainedSpan() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("burst-jump"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);
      add(engine, Scenes.event("b", "task", "连发后快进"));
      gate.scores.getLast().score(36, 60);

      nudge(engine, "n1", "b", "连发一");
      engine.jump(1_000);
      nudge(engine, "n2", "b", "连发二");
      engine.jump(180_000);
      engine.tick(500);

      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertTrue(preemptReasons(engine).isEmpty());
    }
  }

  @Test
  void duplicateNudgeIdDoesNotCountAsTwoDistinctNudges() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("dup-nudge"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);
      add(engine, Scenes.event("b", "task", "重复催促"));
      gate.scores.getLast().score(56, 60);

      var firstNudge =
          Scenes.materialize(
              Scenes.event("n1", "nudge", "首次催促").put("replyTo", "b"), engine.now());
      engine.arrive(firstNudge);
      engine.jump(125_000);
      engine.arrive(firstNudge);
      assertThrows(IllegalArgumentException.class, () -> nudge(engine, "n1", "b", "重复ID催促"));
      engine.tick(500);

      assertEquals(1, engine.tasks.get("b").points(engine.now()).nudgeCount());
      assertEquals("a", engine.state().get("focus").asText());
      assertTrue(preemptReasons(engine).isEmpty());
    }
  }

  @Test
  void nudgeOutsideThirtyMinuteRollingWindowAgesOut() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("expired-window"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);
      add(engine, Scenes.event("b", "task", "超窗催促"));
      gate.scores.getLast().score(88, 30);

      nudge(engine, "n1", "b", "三十一分钟前催促");
      engine.jump(31 * 60 * 1000L);
      nudge(engine, "n2", "b", "当前催促");
      engine.tick(500);

      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertTrue(preemptReasons(engine).isEmpty());
    }
  }

  @Test
  void sustainedNudgesCannotPreemptWhenTrailingOrBelowNormalMargin() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("low-margin"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(70, 70);

      add(engine, Scenes.event("b", "task", "仍落后"));
      gate.scores.getLast().score(36, 60);
      add(engine, Scenes.event("c", "task", "分差不足"));
      gate.scores.getLast().score(48, 70);

      nudge(engine, "nb1", "b", "催落后一");
      nudge(engine, "nc1", "c", "催不足一");
      engine.jump(125_000);
      nudge(engine, "nb2", "b", "催落后二");
      nudge(engine, "nc2", "c", "催不足二");
      engine.tick(130_000);

      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertTrue(preemptReasons(engine).isEmpty());
    }
  }

  @Test
  void sustainedNudgesCannotPreemptBeforeNotBeforeWindow() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("not-before"), Mode.INTERRUPT, gate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      gate.scores.getFirst().score(50, 50);

      var notBefore = engine.now().plusSeconds(600);
      add(engine, Scenes.event("b", "task", "未到窗口任务"));
      gate.scores
          .getLast()
          .done()
          .accept(
              new ModelDriver.Reply(
                  str(new Score(36, 60, "score", new Times(notBefore, null, null, null))), null));

      nudge(engine, "n1", "b", "提前催一");
      engine.jump(120_000);
      nudge(engine, "n2", "b", "提前催二");
      engine.tick(1_000);

      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(0, gate.cancelled);
      assertTrue(preemptReasons(engine).isEmpty());
    }
  }

  @Test
  void highFocusScoreScalesMarginAndFastSwitchRemainsDistinct() throws Exception {
    var highGate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("high-focus"), Mode.INTERRUPT, highGate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      highGate.scores.getFirst().score(85, 85);
      add(engine, Scenes.event("b", "task", "高分对决"));
      highGate.scores.getLast().score(64, 90);

      nudge(engine, "n1", "b", "高分催一");
      engine.jump(120_000);
      nudge(engine, "n2", "b", "高分催二");
      engine.tick(1);

      assertEquals("b", engine.state().get("focus").asText());
      assertEquals(List.of("sustained_nudges"), preemptReasons(engine));
    }

    var fastGate = new EngineTest.Gate();
    try (var engine = newEngine(dir.resolve("fast-switch"), Mode.INTERRUPT, fastGate)) {
      add(engine, Scenes.list("a", "step1", "step2"));
      fastGate.scores.getFirst().score(50, 50);
      add(engine, Scenes.event("b", "task", "强分差快切"));
      fastGate.scores.getLast().score(44, 60);

      nudge(engine, "n1", "b", "连发快切一");
      engine.tick(1_000);
      nudge(engine, "n2", "b", "连发快切二");
      engine.tick(1);

      assertEquals("b", engine.state().get("focus").asText());
      var reasons = preemptReasons(engine);
      assertFalse(reasons.isEmpty());
      assertFalse(reasons.contains("sustained_nudges"));
    }
  }
}
