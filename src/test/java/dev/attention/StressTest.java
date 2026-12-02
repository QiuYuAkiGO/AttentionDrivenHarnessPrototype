package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class StressTest {
  @Test
  void quantitiesRequireTheRequestedNumberAndUnit() {
    assertTrue(Assess.hasQuantity("完成续约8家，待续约2家", "8家"));
    assertTrue(Assess.hasQuantity("满意度为92%。", "92%"));
    for (String wrong : List.of("18家", "0.8家", "-8家", "8人"))
      assertFalse(Assess.hasQuantity(wrong, "8家"));
  }

  @TempDir Path dir;
  final List<Trace> log = new ArrayList<>();

  void add(long ms, String kind, String id, ObjectNode data) {
    log.add(new Trace(log.size() + 1, Scenes.BASE.plusMillis(ms), ms, kind, id, data));
  }

  void arrival(String id, Times times) {
    var e = new Event(id, "同事", "task", "", "测试事项", Scenes.BASE, times, null, List.of(), List.of());
    add(0, "arrival", id, obj("event", e));
  }

  void score(String id, int revision, int importance, long ms) {
    add(
        ms,
        "score_applied",
        id,
        obj("revision", revision, "score", new Score(importance, 50, "依据", Times.EMPTY)));
  }

  @Test
  void importanceUsesOnlyTheAppliedRevisionFromTheSpecifiedFollowup() {
    var check = Scenes.check("importanceRise", "id", "form", "by", "halt", "min", 10);
    arrival("form", Times.EMPTY);
    score("form", 1, 10, 0);
    score("form", 2, 55, 0);
    var followup = Scenes.event("halt", "message", "现场已停工").put("replyTo", "form");
    add(0, "arrival", "halt", obj("event", Scenes.materialize(followup, Scenes.BASE)));
    add(1, "score_request", "form", obj("revision", 3, "trigger", "halt"));
    add(2, "score_result", "form", obj("revision", 3, "trigger", "halt"));
    assertFalse(StressChecks.measure(check, log).required("passed").asBoolean());
    score("form", 3, 60, 3);
    score("form", 4, 95, 4);
    var measurement = StressChecks.measure(check, log);
    assertEquals(55, measurement.required("before").asInt());
    assertEquals(60, measurement.required("after").asInt());
    assertFalse(measurement.required("passed").asBoolean());
    check.put("min", 5);
    assertTrue(StressChecks.measure(check, log).required("passed").asBoolean());
    check.put("by", "other");
    assertTrue(StressChecks.measure(check, log).required("actual").isNull());
  }

  @Test
  void contentionNeedsOverlappingEligibilityAndSwitchCountsExcludeNormalCompletion() {
    Instant t = Scenes.BASE.plusMillis(100);
    arrival("active", Times.EMPTY);
    arrival("later", new Times(t, null, null, null));
    arrival("expires", new Times(null, null, t, null));
    arrival("unscored", Times.EMPTY);
    score("active", 1, 65, 0);
    score("later", 1, 70, 0);
    score("expires", 1, 80, 0);
    add(100, "clock_jump", null, obj());
    add(101, "completed", "active", obj());
    score("unscored", 1, 90, 102);
    var c =
        Scenes.check(
            "contenders", "ids", List.of("active", "later", "expires", "unscored"), "min", 3);
    var measurement = StressChecks.measure(c, log);
    assertEquals(2, measurement.required("actual").asInt());
    assertFalse(measurement.required("passed").asBoolean());
    c.put("min", 2);
    assertTrue(StressChecks.measure(c, log).required("passed").asBoolean());
    var cap = Scenes.check("maxPreemptions", "max", 0);
    add(103, "focused", "later", obj());
    assertTrue(StressChecks.measure(cap, log).required("passed").asBoolean());
    add(104, "preempt", "later", obj("to", "unscored"));
    assertFalse(StressChecks.measure(cap, log).required("passed").asBoolean());
  }

  @Test
  void supplementalSuiteIsAvailableSeparatelyAndKeepsItsEvidence() throws Exception {
    var cases = Scenes.stress();
    var catalog = Scenes.catalog();
    assertEquals(4, cases.size());
    assertEquals(6, Scenes.fixed().size());
    assertEquals(10 + Scenes.escalation().size(), catalog.stream().map(Scenes.Case::id).distinct().count());
    for (var c : cases) {
      assertTrue(catalog.stream().anyMatch(entry -> entry.id().equals(c.id())));
      var scene = c.variants().getFirst();
      var arrived = new HashSet<String>();
      for (var delivery : scene.script()) {
        for (var mark : delivery.when()) assertTrue(arrived.contains(mark.event()), mark::toString);
        if (delivery.event() != null) {
          var event = Scenes.materialize(delivery.event(), Scenes.BASE);
          assertTrue(arrived.containsAll(event.links()), event::id);
          assertTrue(arrived.add(event.id()), event::id);
        }
      }
    }
    var cfg = Config.load("mock", null);
    Evaluation.run(cfg, dir, "stress", null, 3, 1L);
    var summary = M.readTree(dir.resolve("summary.json").toFile());
    assertEquals("stress", summary.required("suite").asText());
    assertEquals(24, summary.required("trials").size());
    for (var trial : summary.required("trials")) {
      assertTrue(Files.isRegularFile(dir.resolve(trial.required("result").asText())));
      assertFalse(trial.required("measurements").get(0).isEmpty());
    }
    assertThrows(
        IllegalArgumentException.class, () -> Evaluation.run(cfg, dir, "public", null, 1, 1L));
  }

  @ParameterizedTest
  @EnumSource(Mode.class)
  void rotatingContendersMustHoldTheLeadIndividually(Mode mode) throws Exception {
    var gate = new EngineTest.Gate();
    try (var data = getClass().getResourceAsStream("/scenarios/jitter-control.json");
        var e =
            new Engine(
                Config.load("mock", null),
                mode,
                Scenes.GENERAL,
                Scenes.BASE,
                new Ledger(dir),
                gate)) {
      var scenario = M.readTree(Objects.requireNonNull(data));
      var base = scenario.required("initial");
      var expected = scenario.required("expected");
      String initial = base.required("id").asText(), winner = expected.required("winner").asText();
      String[] items = M.treeToValue(base.required("items"), String[].class);
      var checklist = Scenes.list(initial, items);
      e.arrive(Scenes.materialize(checklist, e.now()));
      int score = base.required("score").asInt();
      gate.scores.getLast().score(score, score);
      gate.work.getLast().step(initial, 0, items[0]);
      var pending = gate.work.getLast();
      pending.chunk().accept("正在核对");
      for (var arrival : scenario.required("arrivals")) {
        e.tick(arrival.required("atMs").asLong() - e.elapsed());
        String id = arrival.required("id").asText();
        e.arrive(
            Scenes.materialize(
                Scenes.event(id, "task", arrival.required("text").asText()), e.now()));
        score = arrival.required("score").asInt();
        gate.scores.getLast().score(score, score);
        assertEquals(initial, e.state().required("focus").asText());
      }
      long switchAt = expected.required("switchAtMs").asLong(),
          boundary = expected.required("commitAtMs").asLong();
      e.tick(switchAt - 1 - e.elapsed());
      assertEquals(initial, e.state().required("focus").asText());
      e.tick(1);
      assertEquals(mode == Mode.INTERRUPT ? winner : initial, e.state().required("focus").asText());
      e.tick(boundary - e.elapsed());
      pending.step(initial, 1, items[1]);
      assertEquals(winner, e.state().required("focus").asText());
      assertEquals(mode == Mode.INTERRUPT ? 1 : 2, e.ledger.actions().size());
      gate.work.getLast().message(winner);
      for (int i = 0;
          !e.settled() && i < items.length + scenario.required("arrivals").size();
          i++) {
        var next = gate.work.getLast();
        var input = Requests.input(next.body());
        String id = input.required("event").required("id").asText();
        if (id.equals(initial)) {
          int index = input.required("committed").size();
          next.step(id, index, items[index]);
        } else next.message(id);
      }
      var switches = e.after(0).stream().filter(t -> t.kind().equals("preempt")).toList();
      assertTrue(e.settled());
      assertEquals(1, switches.size());
      assertEquals(mode == Mode.INTERRUPT ? switchAt : boundary, switches.getFirst().elapsedMs());
      var grade =
          Assess.grade(
              e,
              Scenes.scene(
                  List.of(Scenes.send(checklist)),
                  Scenes.items(checklist),
                  Scenes.check("witness", "id", initial, "to", winner)),
              true);
      assertTrue(grade.required("passed").asBoolean(), grade::toString);
      assertEquals(1, grade.required("successfulResumptions").asInt());
      System.out.println(
          mode + " switched once at " + switches.getFirst().elapsedMs() + " ms to " + winner);
    }
  }
}
