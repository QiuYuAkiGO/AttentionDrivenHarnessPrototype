package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class EscalationPolicyTest {
  @TempDir Path dir;

  private static void arrive(Engine engine, ObjectNode event) {
    engine.arrive(Scenes.materialize(event, engine.now()));
  }

  private static void replyNudge(
      EngineTest.Gate.Open open,
      int importance,
      int urgency,
      boolean contextOnly,
      String... targets) {
    ObjectNode raw =
        obj(
            "importance",
            importance,
            "urgency",
            urgency,
            "reason",
            "nudge",
            "contextOnly",
            contextOnly);
    var arr = raw.putArray("nudgeTargets");
    for (String target : targets) {
      arr.add(target);
    }
    open.done().accept(new ModelDriver.Reply(str(raw), null));
  }

  private Path writeDebounceProps(String fileName, String minutes) throws Exception {
    Path props = dir.resolve(fileName);
    Files.writeString(
        props, "ATTENTION_DEBOUNCE_MINUTES=" + minutes + "\n", StandardCharsets.UTF_8);
    return props;
  }

  @Test
  void productionConfigDefaultsToTwoMinutesAndHonorsDebounceMinutesFile() throws Exception {
    assertEquals(500L, Config.load("mock", null, "demo").holdMs());
    assertEquals(120_000L, Config.load("mock", null, "production").holdMs());

    Path threeMinProps = writeDebounceProps("three-min.properties", "3");
    assertEquals(180_000L, Config.load("mock", threeMinProps, "production").holdMs());
    assertEquals(500L, Config.load("mock", threeMinProps, "demo").holdMs());

    Path oneMinProps = writeDebounceProps("one-min.properties", "1");
    assertEquals(60_000L, Config.load("mock", oneMinProps, "production").holdMs());
    assertEquals(500L, Config.load("mock", oneMinProps, "demo").holdMs());
  }

  @Test
  void productionHoldRequiresContinuousLeadHoldsTiesAndAllowsEarlyClearLead() throws Exception {
    Path twoMinProps = writeDebounceProps("two-min.properties", "2");
    Config config = Config.load("mock", twoMinProps, "production");
    assertEquals(120_000L, config.holdMs());
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            config,
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("prod-hold")),
            gate)) {
      arrive(engine, Scenes.list("a", "A1", "A2"));
      gate.scores.getLast().score(40, 40);
      assertEquals("a", engine.state().get("focus").asText());

      arrive(engine, Scenes.event("b", "task", "普通领先"));
      gate.scores.getLast().score(50, 50);
      engine.tick(500);
      assertEquals("a", engine.state().get("focus").asText());
      engine.tick(99_500);
      assertEquals("a", engine.state().get("focus").asText());

      // Lose lead before 2 minutes to verify continuity is required
      int beforeDrop = gate.scores.size();
      arrive(engine, Scenes.event("b_drop", "message", "先降级").put("replyTo", "b"));
      gate.scores.get(beforeDrop).score(10, 10);
      gate.scores.get(beforeDrop + 1).score(40, 40);
      engine.tick(30_000);
      assertEquals("a", engine.state().get("focus").asText());

      // Regain normal lead: must hold full 120_000ms continuously
      int beforeRise = gate.scores.size();
      arrive(engine, Scenes.event("b_rise", "message", "恢复领先").put("replyTo", "b"));
      gate.scores.get(beforeRise).score(10, 10);
      gate.scores.get(beforeRise + 1).score(50, 50);
      engine.tick(119_999);
      assertEquals("a", engine.state().get("focus").asText());
      engine.tick(1);
      assertEquals("b", engine.state().get("focus").asText());

      // Tie holds current focus
      arrive(engine, Scenes.event("c", "task", "同分事项"));
      gate.scores.getLast().score(50, 50);
      engine.tick(180_000);
      assertEquals("b", engine.state().get("focus").asText());

      // Clear lead preempts early without waiting 2 minutes
      arrive(engine, Scenes.event("d", "task", "明显领先"));
      gate.scores.getLast().score(90, 90);
      assertEquals("d", engine.state().get("focus").asText());
    }
  }

  @Test
  void explicitNudgeRegistersOnArrivalIsIdempotentAndCreatesNoStandaloneAction() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            Config.load("mock", null, "demo"),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("explicit-nudge")),
            gate)) {
      arrive(engine, Scenes.event("a", "message", "原任务"));
      gate.scores.getFirst().score(40, 40);
      var p0 = engine.tasks.get("a").points(engine.now());
      assertEquals(40, p0.baseImportance());
      assertEquals(40.0, p0.importance(), 1e-6);
      assertEquals(40, p0.urgency());
      assertEquals(0, p0.nudgeCount());
      assertEquals(0.0, p0.nudgeBonus(), 1e-6);

      // Inbound type=nudge via replyTo registers immediately without waiting for scorer
      Event n1 =
          Scenes.materialize(
              Scenes.event("n1", "nudge", "催一下").put("replyTo", "a"), engine.now());
      engine.arrive(n1);
      var p1 = engine.tasks.get("a").points(engine.now());
      assertEquals(1, p1.nudgeCount());
      assertEquals(4.0, p1.nudgeBonus(), 1e-6);
      assertEquals(44.0, p1.importance(), 1e-6);
      assertEquals(40, p1.urgency());

      // Redelivering the same nudge event id is idempotent
      engine.arrive(n1);
      var p1Dup = engine.tasks.get("a").points(engine.now());
      assertEquals(1, p1Dup.nudgeCount());
      assertEquals(p1.nudgeBonus(), p1Dup.nudgeBonus(), 1e-6);

      // Inbound type=nudge via relatedIds also registers immediately
      ObjectNode n2Raw = Scenes.event("n2", "nudge", "再催一次");
      n2Raw.putArray("relatedIds").add("a");
      arrive(engine, n2Raw);
      var p2 = engine.tasks.get("a").points(engine.now());
      assertEquals(2, p2.nudgeCount());
      assertEquals(28.0, p2.nudgeBonus(), 1e-6);
      assertEquals(68.0, p2.importance(), 1e-6);
      assertEquals(40, p2.urgency());

      // Nudges create no standalone focus or action
      assertEquals("a", engine.state().get("focus").asText());
      gate.work.getFirst().message("a");
      engine.tick(1000);
      assertEquals(1, gate.work.size());
      assertEquals(1, engine.ledger.actions().size());
    }
  }

  @Test
  void neutralRelatedMessagesDoNotCountAsNudges() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            Config.load("mock", null, "demo"),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("neutral-replies")),
            gate)) {
      arrive(engine, Scenes.list("a", "A1", "A2"));
      gate.scores.getLast().score(35, 35);
      arrive(engine, Scenes.event("b", "task", "更高优先事项"));
      gate.scores.getLast().score(50, 50);
      engine.tick(500);
      assertEquals("b", engine.state().get("focus").asText());

      for (int i = 1; i <= 3; i++) {
        int before = gate.scores.size();
        ObjectNode msg = Scenes.event("r" + i, "message", "收到，补充说明" + i);
        if (i % 2 == 1) {
          msg.put("replyTo", "a");
        } else {
          msg.putArray("relatedIds").add("a");
        }
        arrive(engine, msg);
        assertEquals(0, engine.tasks.get("a").points(engine.now()).nudgeCount());
        gate.scores.get(before).score(20, 20);
        if (gate.scores.size() > before + 1) {
          gate.scores.get(before + 1).score(35, 35);
        }
      }

      var pa = engine.tasks.get("a").points(engine.now());
      assertEquals(0, pa.nudgeCount());
      assertEquals(0.0, pa.nudgeBonus(), 1e-6);
      assertEquals(35.0, pa.importance(), 1e-6);
      engine.tick(1000);
      assertEquals("b", engine.state().get("focus").asText());
    }
  }

  @Test
  void freeTextNudgeTargetsOnlyBoostRelatedOpenTasksAndContextOnlyHasNoAction() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            Config.load("mock", null, "demo"),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("freetext-nudge")),
            gate)) {
      arrive(engine, Scenes.event("done", "message", "已处理工单"));
      gate.scores.getLast().score(80, 80);
      gate.work.getLast().message("done");
      assertEquals(State.DONE, engine.tasks.get("done").state);

      arrive(engine, Scenes.event("a", "message", "开放工单A"));
      gate.scores.getLast().score(40, 40);
      arrive(engine, Scenes.event("b", "message", "无关工单B"));
      gate.scores.getLast().score(40, 40);
      assertEquals("a", engine.state().get("focus").asText());
      int workBefore = gate.work.size();

      int scoreIdx = gate.scores.size();
      ObjectNode m1 = Scenes.event("m1", "message", "工单A麻烦快点处理");
      m1.putArray("relatedIds").add("a").add("done");
      arrive(engine, m1);
      assertEquals(0, engine.tasks.get("a").points(engine.now()).nudgeCount());

      // Score for m1 arrives first; target filtering must reject unrelated, done, and missing ids
      replyNudge(gate.scores.get(scoreIdx), 85, 85, true, "a", "b", "done", "missing");

      var pa = engine.tasks.get("a").points(engine.now());
      assertEquals(1, pa.nudgeCount());
      assertEquals(4.0, pa.nudgeBonus(), 1e-6);
      assertEquals(44.0, pa.importance(), 1e-6);
      assertEquals(40, pa.urgency());

      var pb = engine.tasks.get("b").points(engine.now());
      assertEquals(0, pb.nudgeCount());
      assertEquals(0.0, pb.nudgeBonus(), 1e-6);
      assertEquals(40.0, pb.importance(), 1e-6);

      var pDone = engine.tasks.get("done").points(engine.now());
      assertEquals(0, pDone.nudgeCount());
      assertEquals(0.0, pDone.nudgeBonus(), 1e-6);
      assertFalse(engine.tasks.containsKey("missing"));

      // contextOnly=true must not steal focus or dispatch standalone work even with high score
      engine.tick(1000);
      assertEquals("a", engine.state().get("focus").asText());
      assertEquals(workBefore, gate.work.size());
    }
  }

  @Test
  void nudgeCurveCapsAtNinetySixPreservesHigherBaseAndYieldsToMoreSevereCompetitor()
      throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            Config.load("mock", null, "demo"),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("cap-and-severe")),
            gate)) {
      // Verify exact 0 / 4 / 28 / 40 curve and 3+ cap without raising urgency
      arrive(engine, Scenes.list("a", "A1", "A2"));
      gate.scores.getLast().score(30, 30);
      var p0 = engine.tasks.get("a").points(engine.now());
      assertEquals(0.0, p0.nudgeBonus(), 1e-6);
      assertEquals(30.0, p0.importance(), 1e-6);

      arrive(engine, Scenes.event("n1", "nudge", "催1").put("replyTo", "a"));
      var p1 = engine.tasks.get("a").points(engine.now());
      assertEquals(1, p1.nudgeCount());
      assertEquals(4.0, p1.nudgeBonus(), 1e-6);
      assertEquals(34.0, p1.importance(), 1e-6);
      assertEquals(30, p1.urgency());

      arrive(engine, Scenes.event("n2", "nudge", "催2").put("replyTo", "a"));
      var p2 = engine.tasks.get("a").points(engine.now());
      assertEquals(2, p2.nudgeCount());
      assertEquals(28.0, p2.nudgeBonus(), 1e-6);
      assertEquals(58.0, p2.importance(), 1e-6);
      assertEquals(30, p2.urgency());

      arrive(engine, Scenes.event("n3", "nudge", "催3").put("replyTo", "a"));
      var p3 = engine.tasks.get("a").points(engine.now());
      assertEquals(3, p3.nudgeCount());
      assertEquals(40.0, p3.nudgeBonus(), 1e-6);
      assertEquals(70.0, p3.importance(), 1e-6);
      assertEquals(30, p3.urgency());

      arrive(engine, Scenes.event("n4", "nudge", "催4").put("replyTo", "a"));
      arrive(engine, Scenes.event("n5", "nudge", "催5").put("replyTo", "a"));
      var p5 = engine.tasks.get("a").points(engine.now());
      assertEquals(40.0, p5.nudgeBonus(), 1e-6);
      assertEquals(70.0, p5.importance(), 1e-6);
      assertEquals(p3.priority(), p5.priority(), 1e-6);
      assertEquals(30, p5.urgency());

      // High-base task repeatedly nudged caps effective importance at 96 (not 100)
      arrive(engine, Scenes.list("hi", "H1", "H2"));
      gate.scores.getLast().score(82, 85);
      arrive(engine, Scenes.event("nh1", "nudge", "催高1").put("replyTo", "hi"));
      assertEquals(86.0, engine.tasks.get("hi").points(engine.now()).importance(), 1e-6);
      arrive(engine, Scenes.event("nh2", "nudge", "催高2").put("replyTo", "hi"));
      arrive(engine, Scenes.event("nh3", "nudge", "催高3").put("replyTo", "hi"));
      var pHi = engine.tasks.get("hi").points(engine.now());
      assertEquals(96.0, pHi.importance(), 1e-6);
      assertEquals(85, pHi.urgency());
      engine.tick(500);
      assertEquals("hi", engine.state().get("focus").asText());

      // Truly more severe competing incident (>96 base importance) preserves its higher base
      // even when nudged and beats the repeatedly nudged high-base task
      arrive(engine, Scenes.list("severe", "止损", "恢复"));
      gate.scores.getLast().score(98, 90);
      arrive(engine, Scenes.event("ns1", "nudge", "催严重").put("replyTo", "severe"));
      var pSevere = engine.tasks.get("severe").points(engine.now());
      assertEquals(98.0, pSevere.importance(), 1e-6);
      assertEquals(90, pSevere.urgency());
      assertTrue(pSevere.importance() > pHi.importance());
      assertTrue(pSevere.priority() > pHi.priority());
      engine.tick(500);
      assertEquals("severe", engine.state().get("focus").asText());
    }
  }

  @Test
  void thirtyMinuteRollingWindowExpiresEachNudgeIndependentlyViaTick() throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            Config.load("mock", null, "demo"),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("rolling-window")),
            gate)) {
      arrive(engine, Scenes.list("a", "A1", "A2"));
      gate.scores.getLast().score(30, 30);

      // t = 0m: first nudge
      arrive(engine, Scenes.event("n1", "nudge", "催1").put("replyTo", "a"));
      var p1 = engine.tasks.get("a").points(engine.now());
      double bonus1 = p1.nudgeBonus();
      assertEquals(1, p1.nudgeCount());
      assertEquals(4.0, bonus1, 1e-6);

      // t = 10m: second nudge while first is still active
      engine.tick(10 * 60_000L);
      arrive(engine, Scenes.event("n2", "nudge", "催2").put("replyTo", "a"));
      var p2 = engine.tasks.get("a").points(engine.now());
      double bonus2 = p2.nudgeBonus();
      assertEquals(2, p2.nudgeCount());
      assertTrue(bonus2 > bonus1);

      // t = 29m59s: both nudges still inside 30-minute rolling window
      engine.tick(19 * 60_000L + 59_000L);
      var pBeforeExpiry = engine.tasks.get("a").points(engine.now());
      assertEquals(2, pBeforeExpiry.nudgeCount());
      assertTrue(pBeforeExpiry.nudgeBonus() > 0.0);

      // t = 30m01s: n1 expired, n2 remains active
      engine.tick(2_000L);
      var pAfterFirstExpiry = engine.tasks.get("a").points(engine.now());
      assertEquals(1, pAfterFirstExpiry.nudgeCount());
      assertTrue(pAfterFirstExpiry.nudgeBonus() > 0.0);
      assertTrue(pAfterFirstExpiry.nudgeBonus() < pBeforeExpiry.nudgeBonus());
      assertEquals(30.0 + pAfterFirstExpiry.nudgeBonus(), pAfterFirstExpiry.importance(), 1e-6);

      // t = 40m01s: n2 also expired
      engine.tick(10 * 60_000L);
      var pAfterAllExpired = engine.tasks.get("a").points(engine.now());
      assertEquals(0, pAfterAllExpired.nudgeCount());
      assertEquals(0.0, pAfterAllExpired.nudgeBonus(), 1e-6);
      assertEquals(30.0, pAfterAllExpired.importance(), 1e-6);
    }
  }

  @Test
  void staleRescoreLogsAuditOnlyWhileIndependentFollowUpMessagesRemainEffective()
      throws Exception {
    var gate = new EngineTest.Gate();
    try (var engine =
        new Engine(
            Config.load("mock", null, "demo"),
            Mode.INTERRUPT,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir.resolve("stale-rev")),
            gate)) {
      arrive(engine, Scenes.list("a", "A1", "A2"));
      gate.scores.getFirst().score(40, 40);

      int m1Idx = gate.scores.size();
      arrive(engine, Scenes.event("m1", "message", "第一次催办").put("replyTo", "a"));
      var m1Score = gate.scores.get(m1Idx);
      var aRescoreOld = gate.scores.get(m1Idx + 1);

      int m2Idx = gate.scores.size();
      arrive(engine, Scenes.event("m2", "message", "第二次催办").put("replyTo", "a"));
      var m2Score = gate.scores.get(m2Idx);
      var aRescoreNew = gate.scores.get(m2Idx + 1);

      // Newer revision completes first
      replyNudge(m2Score, 30, 30, true, "a");
      aRescoreNew.score(60, 60);
      assertEquals(60, engine.tasks.get("a").points(engine.now()).baseImportance());
      assertEquals(1, engine.tasks.get("a").points(engine.now()).nudgeCount());

      // Stale rescore for a must be ignored and audited only
      aRescoreOld.score(20, 20);
      assertEquals(60, engine.tasks.get("a").points(engine.now()).baseImportance());
      assertTrue(engine.after(0).stream().anyMatch(t -> "stale_score".equals(t.kind())));

      // Independent message m1's score arriving later still applies its nudge target
      replyNudge(m1Score, 30, 30, true, "a");
      var pa = engine.tasks.get("a").points(engine.now());
      assertEquals(60, pa.baseImportance());
      assertEquals(2, pa.nudgeCount());
      assertEquals(28.0, pa.nudgeBonus(), 1e-6);
      assertEquals(88.0, pa.importance(), 1e-6);
    }
  }

  @Test
  void escalationCatalogIsNonEmptyAndHasUniqueCaseIds() {
    var escalation = Scenes.escalation();
    assertFalse(escalation.isEmpty());
    assertEquals(
        escalation.size(), escalation.stream().map(Scenes.Case::id).distinct().count());
  }
}
