package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class SerialSchedulingTest {
  @TempDir Path dir;
  SerialDriver driver;
  Engine engine;

  record ScoreSpec(
      int importance,
      int urgency,
      double importanceDrift,
      double urgencyDrift,
      int validForMinutes,
      String reason) {
    static ScoreSpec of(int importance, int urgency) {
      return new ScoreSpec(importance, urgency, 0, 0, 60, "依据");
    }
  }

  static final class SerialDriver implements ModelDriver {
    static final ScoreSpec DEFAULT_SCORE = ScoreSpec.of(50, 40);

    final class Slot {
      final boolean stream;
      final ObjectNode body;
      final Consumer<String> chunk;
      final Consumer<Reply> done;
      final Consumer<String> failed;
      boolean cancelled;

      Slot(
          boolean stream,
          ObjectNode body,
          Consumer<String> chunk,
          Consumer<Reply> done,
          Consumer<String> failed) {
        this.stream = stream;
        this.body = body;
        this.chunk = chunk;
        this.done = done;
        this.failed = failed;
      }

      JsonNode input() {
        return Requests.input(body);
      }

      List<String> candidateIds() {
        var ids = new ArrayList<String>();
        for (JsonNode candidate : input().path("candidates")) {
          ids.add(candidate.path("target").path("id").asText());
        }
        return ids;
      }

      String executionEventId() {
        return input().path("event").path("id").asText();
      }

      void replyScores(Map<String, ScoreSpec> table) {
        inFlight.remove(this);
        done.accept(new Reply(buildBatchPayload(table), null));
      }

      void replyLateScores(Map<String, ScoreSpec> table) {
        done.accept(new Reply(buildBatchPayload(table), null));
      }

      private String buildBatchPayload(Map<String, ScoreSpec> table) {
        ObjectNode root = M.createObjectNode();
        ArrayNode list = root.putArray("scores");
        for (String id : candidateIds()) {
          ScoreSpec spec = table.getOrDefault(id, DEFAULT_SCORE);
          ObjectNode row = M.createObjectNode();
          row.put("id", id);
          row.put("importance", spec.importance());
          row.put("urgency", spec.urgency());
          row.put("importanceDrift", spec.importanceDrift());
          row.put("urgencyDrift", spec.urgencyDrift());
          row.put("validForMinutes", spec.validForMinutes());
          row.put("reason", spec.reason());
          row.set("times", M.createObjectNode());
          row.putArray("nudgeTargets");
          row.put("contextOnly", false);
          list.add(row);
        }
        return str(root);
      }

      void streamChunk(String piece) {
        chunk.accept(piece);
      }

      void completeAppend(
          String eventId,
          int index,
          String value,
          String completed,
          String remaining,
          String next) {
        inFlight.remove(this);
        done.accept(
            new Reply(
                str(
                    new Step(
                        eventId,
                        "append",
                        index,
                        value,
                        new Checkpoint(completed, remaining, next))),
                null));
      }

      void completeLateAppend(
          String eventId,
          int index,
          String value,
          String completed,
          String remaining,
          String next) {
        done.accept(
            new Reply(
                str(
                    new Step(
                        eventId,
                        "append",
                        index,
                        value,
                        new Checkpoint(completed, remaining, next))),
                null));
      }

      void completeNotify(String eventId, String value, String completed) {
        inFlight.remove(this);
        done.accept(
            new Reply(
                str(new Step(eventId, "notify", 0, value, new Checkpoint(completed, "", "done"))),
                null));
      }
    }

    final List<Slot> scores = new ArrayList<>();
    final List<Slot> work = new ArrayList<>();
    final Set<Slot> inFlight = new LinkedHashSet<>();
    int maxInFlight;
    boolean scoreAndWorkOverlapped;

    @Override
    public Call request(
        boolean stream,
        ObjectNode body,
        Consumer<String> chunk,
        Consumer<Reply> done,
        Consumer<String> failed) {
      Slot slot = new Slot(stream, body, chunk, done, failed);
      (stream ? work : scores).add(slot);
      inFlight.add(slot);
      maxInFlight = Math.max(maxInFlight, inFlight.size());
      boolean hasScore = inFlight.stream().anyMatch(s -> !s.stream);
      boolean hasWork = inFlight.stream().anyMatch(s -> s.stream);
      if (hasScore && hasWork) scoreAndWorkOverlapped = true;
      return () -> {
        slot.cancelled = true;
        inFlight.remove(slot);
      };
    }

    Slot openScore() {
      List<Slot> active = inFlight.stream().filter(s -> !s.stream).toList();
      assertTrue(active.size() <= 1, "同时存在多个在途评分请求: " + active.size());
      return active.isEmpty() ? null : active.getFirst();
    }

    Slot openWork() {
      List<Slot> active = inFlight.stream().filter(s -> s.stream).toList();
      assertTrue(active.size() <= 1, "同时存在多个在途执行步骤: " + active.size());
      return active.isEmpty() ? null : active.getFirst();
    }

    Slot requireOpenScore() {
      Slot slot = openScore();
      assertNotNull(slot, "预期存在在途评分批次");
      return slot;
    }

    Slot requireOpenWork(String expectedEventId) {
      Slot slot = openWork();
      assertNotNull(slot, "预期存在在途执行步骤: " + expectedEventId);
      assertEquals(expectedEventId, slot.executionEventId());
      return slot;
    }

    void drainScores(Map<String, ScoreSpec> table) {
      for (int i = 0; i < 8; i++) {
        Slot slot = openScore();
        if (slot == null) {
          assertStrictlySerial();
          return;
        }
        slot.replyScores(table);
      }
      fail("评分批次未收敛");
    }

    void assertStrictlySerial() {
      assertTrue(maxInFlight <= 1, "同一运行中出现并发模型推理，最大并发数=" + maxInFlight);
      assertFalse(scoreAndWorkOverlapped, "同一运行中评分与执行出现并发重叠");
    }
  }

  @BeforeEach
  void init() throws Exception {
    driver = new SerialDriver();
    engine =
        new Engine(
            Config.load("mock", null, "serial"),
            Mode.BOUNDARY,
            Scenes.GENERAL,
            Scenes.BASE,
            new Ledger(dir),
            driver);
  }

  @AfterEach
  void tearDown() {
    try {
      driver.assertStrictlySerial();
    } finally {
      engine.close();
    }
  }

  private void add(ObjectNode event) {
    engine.arrive(Scenes.materialize(event, engine.now()));
  }

  private String focus() {
    JsonNode node = engine.state().get("focus");
    return node == null || node.isNull() ? null : node.asText();
  }

  private List<String> actionValues() {
    return engine.ledger.actions().stream().map(Action::value).toList();
  }

  @Test
  void normalArrivalWaitsForStepBoundaryAndNeverOverlapsScoringWithExecution() {
    add(Scenes.list("survey", "测温", "采样", "归档"));
    driver.drainScores(Map.of("survey", ScoreSpec.of(50, 50)));
    assertEquals("survey", focus());

    var step0 = driver.requireOpenWork("survey");
    int scoresBeforeArrival = driver.scores.size();

    add(Scenes.event("memo", "task", "整理值班备忘"));
    engine.tick(2_000);

    assertNull(driver.openScore());
    assertEquals(scoresBeforeArrival, driver.scores.size());
    assertFalse(step0.cancelled);
    assertEquals("survey", focus());
    driver.assertStrictlySerial();

    step0.completeAppend("survey", 0, "测温", "已测温", "采样、归档", "采样");
    var batch = driver.requireOpenScore();
    assertEquals(Set.of("survey", "memo"), Set.copyOf(batch.candidateIds()));

    // Lead of 9 is below switch margin; focus stays on survey.
    batch.replyScores(Map.of("survey", ScoreSpec.of(50, 50), "memo", ScoreSpec.of(59, 59)));
    driver.drainScores(Map.of("survey", ScoreSpec.of(50, 50), "memo", ScoreSpec.of(59, 59)));
    assertEquals("survey", focus());

    var step1 = driver.requireOpenWork("survey");
    step1.completeAppend("survey", 1, "采样", "已采样", "归档", "归档");
    driver.drainScores(Map.of("survey", ScoreSpec.of(50, 50), "memo", ScoreSpec.of(50, 50)));
    assertEquals("survey", focus());

    var step2 = driver.requireOpenWork("survey");
    step2.completeAppend("survey", 2, "归档", "已归档", "", "done");
    driver.drainScores(Map.of("memo", ScoreSpec.of(50, 50)));
    assertEquals("memo", focus());

    driver.requireOpenWork("memo").completeNotify("memo", "备忘已记", "完成");
    assertEquals(List.of("测温", "采样", "归档", "备忘已记"), actionValues());
    assertTrue(engine.settled());
  }

  @Test
  void firstNormalPreemptionHasNoCooldownThenSecondEnforcesExactThirtySecondBoundary() {
    add(Scenes.list("alpha", "甲一", "甲二"));
    driver.drainScores(Map.of("alpha", ScoreSpec.of(40, 40)));
    var a0 = driver.requireOpenWork("alpha");

    add(Scenes.list("beta", "乙一", "乙二", "乙三"));
    a0.completeAppend("alpha", 0, "甲一", "甲一完成", "甲二", "甲二");
    driver.drainScores(Map.of("alpha", ScoreSpec.of(40, 40), "beta", ScoreSpec.of(70, 70)));

    // First actual preemption has no cooldown and switches at elapsed = 0.
    assertEquals("beta", focus());
    assertEquals(0L, engine.elapsed());

    var b0 = driver.requireOpenWork("beta");
    add(Scenes.event("gamma", "task", "高优巡检"));
    engine.tick(29_999);
    assertFalse(b0.cancelled);

    b0.completeAppend("beta", 0, "乙一", "乙一完成", "乙二、乙三", "乙二");
    var scores =
        Map.of(
            "alpha", ScoreSpec.of(40, 40),
            "beta", ScoreSpec.of(60, 60),
            "gamma", ScoreSpec.of(95, 95));
    driver.drainScores(scores);

    // At 29,999 ms, cooldown still blocks normal preemption.
    assertEquals("beta", focus());
    var b1 = driver.requireOpenWork("beta");

    // Crossing 30,000 ms mid-step must not revoke beta's running step.
    engine.tick(1);
    assertEquals(30_000L, engine.elapsed());
    assertFalse(b1.cancelled);
    assertEquals("beta", focus());

    // At the legal boundary at 30,000 ms, gamma preempts beta.
    b1.completeAppend("beta", 1, "乙二", "乙二完成", "乙三", "乙三");
    driver.drainScores(scores);
    assertEquals("gamma", focus());

    List<Trace> preempts =
        engine.after(0).stream().filter(t -> "preempt".equals(t.kind())).toList();
    assertTrue(
        preempts.stream()
            .anyMatch(t -> "beta".equals(t.data().path("to").asText()) && t.elapsedMs() == 0L));
    assertTrue(
        preempts.stream()
            .anyMatch(
                t -> "gamma".equals(t.data().path("to").asText()) && t.elapsedMs() == 30_000L));

    driver.requireOpenWork("gamma").completeNotify("gamma", "巡检完成", "完成");
    driver.drainScores(scores);
    assertEquals("beta", focus());
    driver.requireOpenWork("beta").completeAppend("beta", 2, "乙三", "乙三完成", "", "done");
    driver.drainScores(scores);
    assertEquals("alpha", focus());
    driver.requireOpenWork("alpha").completeAppend("alpha", 1, "甲二", "甲二完成", "", "done");

    assertEquals(List.of("甲一", "乙一", "乙二", "巡检完成", "乙三", "甲二"), actionValues());
    assertTrue(engine.settled());
  }

  @Test
  void businessClockFastForwardDoesNotClearMonotonicCooldown() {
    add(Scenes.list("jobA", "A1", "A2"));
    driver.drainScores(Map.of("jobA", ScoreSpec.of(40, 40)));
    var a0 = driver.requireOpenWork("jobA");

    add(Scenes.list("jobB", "B1", "B2", "B3"));
    a0.completeAppend("jobA", 0, "A1", "A1完成", "A2", "A2");
    driver.drainScores(Map.of("jobA", ScoreSpec.of(40, 40), "jobB", ScoreSpec.of(70, 70)));
    assertEquals("jobB", focus());

    var b0 = driver.requireOpenWork("jobB");
    add(Scenes.event("jobC", "task", "紧急复核"));

    // Fast-forward business clock by 3 minutes; monotonic elapsed stays 0.
    engine.jump(180_000);
    assertEquals(0L, engine.elapsed());
    assertFalse(b0.cancelled);

    b0.completeAppend("jobB", 0, "B1", "B1完成", "B2、B3", "B2");
    var scores =
        Map.of(
            "jobA", ScoreSpec.of(40, 40),
            "jobB", ScoreSpec.of(60, 60),
            "jobC", ScoreSpec.of(95, 95));
    driver.drainScores(scores);
    assertEquals("jobB", focus());

    var b1 = driver.requireOpenWork("jobB");
    engine.tick(30_000);
    assertFalse(b1.cancelled);

    b1.completeAppend("jobB", 1, "B2", "B2完成", "B3", "B3");
    driver.drainScores(scores);
    assertEquals("jobC", focus());
  }

  @Test
  void businessFastForwardActivatesScheduledAndDriftingTasksAndNaturalContinuationIgnoresCooldown() {
    add(Scenes.event("warmup", "task", "开机自检"));
    add(Scenes.list("batch", "盘点一", "盘点二", "盘点三"));
    driver.drainScores(Map.of("warmup", ScoreSpec.of(75, 75), "batch", ScoreSpec.of(50, 50)));
    assertEquals("warmup", focus());

    // Completing warmup hands focus to batch via natural continuation (not a preemption).
    driver.requireOpenWork("warmup").completeNotify("warmup", "自检通过", "自检完成");
    driver.drainScores(Map.of("batch", ScoreSpec.of(50, 50)));
    assertEquals("batch", focus());

    var step0 = driver.requireOpenWork("batch");
    add(
        Scenes.times(
            Scenes.event("bell", "reminder", "两分钟后核对冷链温度"), 120_000L, 180_000L, null, null));
    add(Scenes.event("rising", "task", "临近截止的出库单"));

    step0.completeAppend("batch", 0, "盘点一", "盘点一完成", "盘点二、盘点三", "盘点二");
    var scoresAtBase =
        Map.of(
            "batch", ScoreSpec.of(50, 50),
            "bell", ScoreSpec.of(90, 90),
            "rising", new ScoreSpec(45, 45, 10, 10, 60, "随时间升温"));
    driver.drainScores(scoresAtBase);
    assertEquals("batch", focus());

    var step1 = driver.requireOpenWork("batch");
    engine.jump(120_000);
    assertFalse(step1.cancelled);
    assertEquals("batch", focus());

    step1.completeAppend("batch", 1, "盘点二", "盘点二完成", "盘点三", "盘点三");
    var scoresAfterJump =
        Map.of(
            "batch", ScoreSpec.of(50, 50),
            "bell", ScoreSpec.of(90, 90),
            "rising", ScoreSpec.of(65, 65));
    driver.drainScores(scoresAfterJump);

    // Natural continuation did not start cooldown, so bell preempts immediately at elapsed = 0.
    assertEquals("bell", focus());
    assertEquals(0L, engine.elapsed());

    // After bell completes at elapsed = 0 (cooldown active), natural continuation still runs.
    driver.requireOpenWork("bell").completeNotify("bell", "请核对冷链温度", "已提醒");
    driver.drainScores(scoresAfterJump);
    assertEquals("rising", focus());
    assertEquals(0L, engine.elapsed());

    driver.requireOpenWork("rising").completeNotify("rising", "出库单已发", "出库完成");
    driver.drainScores(scoresAfterJump);
    assertEquals("batch", focus());
    driver.requireOpenWork("batch").completeAppend("batch", 2, "盘点三", "盘点三完成", "", "done");

    assertEquals(
        List.of("自检通过", "盘点一", "盘点二", "请核对冷链温度", "出库单已发", "盘点三"),
        actionValues());
    assertTrue(engine.settled());
  }

  @Test
  void criticalEventCancelsInFlightScoringRunsWithoutPriorScoringAndIgnoresLateScore() {
    add(Scenes.event("regular", "task", "常规归档"));
    var inFlightScore = driver.requireOpenScore();
    int scoresBeforeCrit = driver.scores.size();

    add(Scenes.event("alarm", "task", "紧急断电保护").put("isCritical", true));

    assertTrue(inFlightScore.cancelled);
    assertEquals(scoresBeforeCrit, driver.scores.size());
    assertEquals("alarm", focus());
    var alarmWork = driver.requireOpenWork("alarm");
    driver.assertStrictlySerial();

    // Late score reply for the cancelled batch must be ignored.
    inFlightScore.replyLateScores(Map.of("regular", ScoreSpec.of(99, 99)));
    assertEquals("alarm", focus());
    assertEquals(alarmWork, driver.openWork());

    alarmWork.completeNotify("alarm", "已切断电源", "保护完成");
    driver.drainScores(Map.of("regular", ScoreSpec.of(35, 35)));
    assertEquals("regular", focus());
    driver.requireOpenWork("regular").completeNotify("regular", "归档完毕", "完成");

    assertEquals(List.of("已切断电源", "归档完毕"), actionValues());
    assertTrue(engine.settled());
  }

  @Test
  void criticalEventCancelsInFlightStepBypassesAndRestartsThirtySecondCooldown() {
    add(Scenes.list("base", "基一", "基二"));
    driver.drainScores(Map.of("base", ScoreSpec.of(40, 40)));
    var base0 = driver.requireOpenWork("base");

    add(Scenes.list("mid", "中一", "中二"));
    base0.completeAppend("base", 0, "基一", "基一完成", "基二", "基二");
    driver.drainScores(Map.of("base", ScoreSpec.of(40, 40), "mid", ScoreSpec.of(70, 70)));
    assertEquals("mid", focus());

    var mid0 = driver.requireOpenWork("mid");
    mid0.streamChunk("未提交的中一草稿");
    engine.tick(10_000);

    int scoresBeforeCrit = driver.scores.size();
    add(Scenes.list("emergency", "急一", "急二", "急三", "急四").put("isCritical", true));

    // Critical event immediately revokes running step without prior scoring and restarts cooldown.
    assertTrue(mid0.cancelled);
    assertEquals(scoresBeforeCrit, driver.scores.size());
    assertEquals("emergency", focus());
    var em0 = driver.requireOpenWork("emergency");
    driver.assertStrictlySerial();

    // Late completion from revoked step must not commit.
    mid0.completeLateAppend("mid", 0, "中一", "中一完成", "中二", "中二");
    assertEquals(List.of("基一"), actionValues());

    add(Scenes.event("challenger", "task", "高优常规复核"));
    var highChallenger =
        Map.of(
            "base", ScoreSpec.of(40, 40),
            "mid", ScoreSpec.of(45, 45),
            "emergency", ScoreSpec.of(50, 50),
            "challenger", ScoreSpec.of(98, 98));

    // At 30,000 ms (when the original cooldown would have ended), restarted cooldown still holds.
    engine.tick(20_000);
    assertEquals(30_000L, engine.elapsed());
    em0.completeAppend("emergency", 0, "急一", "急一完成", "急二、急三、急四", "急二");
    driver.drainScores(highChallenger);
    assertEquals("emergency", focus());

    // At 39,999 ms (1 ms before restarted cooldown ends), challenger is still blocked.
    var em1 = driver.requireOpenWork("emergency");
    engine.tick(9_999);
    assertEquals(39_999L, engine.elapsed());
    em1.completeAppend("emergency", 1, "急二", "急二完成", "急三、急四", "急三");
    driver.drainScores(highChallenger);
    assertEquals("emergency", focus());

    // Reaching 40,000 ms mid-step does not revoke em2; switch happens at em2 boundary.
    var em2 = driver.requireOpenWork("emergency");
    engine.tick(1);
    assertEquals(40_000L, engine.elapsed());
    assertFalse(em2.cancelled);
    assertEquals("emergency", focus());

    em2.completeAppend("emergency", 2, "急三", "急三完成", "急四", "急四");
    driver.drainScores(highChallenger);
    assertEquals("challenger", focus());
    assertTrue(
        engine.after(0).stream()
            .anyMatch(
                t ->
                    "preempt".equals(t.kind())
                        && "challenger".equals(t.data().path("to").asText())
                        && t.elapsedMs() == 40_000L));
  }

  @Test
  void criticalEventHonorsNotBeforeAndNeverPreemptsWhenExpired() {
    add(Scenes.list("steady", "稳一", "稳二"));
    driver.drainScores(Map.of("steady", ScoreSpec.of(45, 45)));
    var s0 = driver.requireOpenWork("steady");

    add(
        Scenes.times(
            Scenes.event("alreadyExpired", "task", "过期加急").put("isCritical", true),
            null,
            null,
            0L,
            null));
    add(
        Scenes.times(
            Scenes.event("missedWindow", "task", "错过窗口加急").put("isCritical", true),
            20_000L,
            null,
            30_000L,
            null));
    add(
        Scenes.times(
            Scenes.event("scheduledCrit", "task", "定时加急").put("isCritical", true),
            60_000L,
            null,
            120_000L,
            null));

    assertFalse(s0.cancelled);
    assertEquals("steady", focus());

    // Jump to 30,000 ms: missedWindow expires at its expiry; scheduledCrit still before notBefore.
    engine.jump(30_000);
    assertFalse(s0.cancelled);
    assertEquals("steady", focus());

    // Jump to 59,999 ms: 1 ms before scheduledCrit.notBefore.
    engine.jump(29_999);
    assertFalse(s0.cancelled);
    assertEquals("steady", focus());

    int scoresBeforeDue = driver.scores.size();
    engine.jump(1);
    assertTrue(s0.cancelled);
    assertEquals(scoresBeforeDue, driver.scores.size());
    assertEquals("scheduledCrit", focus());
    driver.assertStrictlySerial();

    driver.requireOpenWork("scheduledCrit").completeNotify("scheduledCrit", "定时加急已执行", "完成");
    driver.drainScores(Map.of("steady", ScoreSpec.of(45, 45)));
    assertEquals("steady", focus());

    driver.requireOpenWork("steady").completeAppend("steady", 0, "稳一", "稳一完成", "稳二", "稳二");
    driver.drainScores(Map.of("steady", ScoreSpec.of(45, 45)));
    driver.requireOpenWork("steady").completeAppend("steady", 1, "稳二", "稳二完成", "", "done");

    assertEquals(List.of("定时加急已执行", "稳一", "稳二"), actionValues());
    assertTrue(engine.settled());
  }

  @Test
  void resumeRestoresDurableCheckpointAndHandlesLateOutputsAndDuplicateDeliveries() {
    Event doc =
        Scenes.materialize(Scenes.list("doc", "校对封面", "校对正文", "校对尾页"), engine.now());
    engine.arrive(doc);
    var batch1 = driver.requireOpenScore();

    // Duplicate delivery while scoring is in flight must not cancel or stale the batch.
    engine.arrive(doc);
    assertFalse(batch1.cancelled);
    assertEquals(batch1, driver.openScore());
    assertTrue(
        engine.after(0).stream()
            .anyMatch(t -> "redelivery".equals(t.kind()) && "doc".equals(t.eventId())));

    batch1.replyScores(Map.of("doc", ScoreSpec.of(55, 55)));
    assertEquals("doc", focus());

    var step0 = driver.requireOpenWork("doc");
    engine.arrive(doc);
    assertFalse(step0.cancelled);
    step0.completeAppend("doc", 0, "校对封面", "封面已校对", "正文、尾页", "校对正文");

    var step1 = driver.requireOpenWork("doc");
    step1.streamChunk("正文半成品");

    Event flash =
        Scenes.materialize(
            Scenes.event("flash", "task", "立刻广播通知").put("isCritical", true), engine.now());
    engine.arrive(flash);
    assertTrue(step1.cancelled);
    assertEquals("flash", focus());

    // Late step reply from revoked invocation cannot commit.
    step1.completeLateAppend("doc", 1, "校对正文", "不应提交", "尾页", "校对尾页");
    assertEquals(List.of("校对封面"), actionValues());
    assertTrue(
        engine.after(0).stream()
            .anyMatch(t -> "late_output".equals(t.kind()) && "doc".equals(t.eventId())));

    // Clear in-memory state to prove resume restores durable checkpoint and actions from Ledger.
    engine.tasks.get("doc").checkpoint = null;
    engine.tasks.get("doc").actions.clear();

    driver.requireOpenWork("flash").completeNotify("flash", "广播完成", "已广播");
    driver.drainScores(Map.of("doc", ScoreSpec.of(55, 55)));
    assertEquals("doc", focus());

    var resumedStep1 = driver.requireOpenWork("doc");
    JsonNode wireInput = resumedStep1.input();
    assertEquals("封面已校对", wireInput.at("/checkpoint/completed").asText());
    assertEquals("校对正文", wireInput.at("/checkpoint/next").asText());
    assertEquals(1, wireInput.path("committed").size());
    assertEquals("校对封面", wireInput.at("/committed/0/value").asText());

    // Duplicate delivery of an already-completed critical event must not preempt or re-run.
    engine.arrive(flash);
    assertFalse(resumedStep1.cancelled);
    assertEquals("doc", focus());

    resumedStep1.completeAppend("doc", 1, "校对正文", "正文已校对", "尾页", "校对尾页");
    driver.drainScores(Map.of("doc", ScoreSpec.of(55, 55)));
    driver.requireOpenWork("doc").completeAppend("doc", 2, "校对尾页", "全部校对完成", "", "done");

    // Duplicate delivery of completed task does not schedule new scoring or execution.
    engine.arrive(doc);
    assertNull(driver.openScore());
    assertNull(driver.openWork());

    assertEquals(List.of("校对封面", "广播完成", "校对正文", "校对尾页"), actionValues());
    assertEquals(
        1L,
        engine.after(0).stream()
            .filter(t -> "arrival".equals(t.kind()) && "doc".equals(t.eventId()))
            .count());
    assertEquals(
        1L,
        engine.after(0).stream()
            .filter(t -> "arrival".equals(t.kind()) && "flash".equals(t.eventId()))
            .count());
    assertTrue(engine.settled());
  }

  @Test
  void staleBatchScoreAfterNewArrivalIsDiscardedAndFreshBatchDecidesFocus() {
    add(Scenes.event("first", "task", "先到达事项"));
    var staleBatch = driver.requireOpenScore();
    assertEquals(List.of("first"), staleBatch.candidateIds());

    add(Scenes.event("second", "task", "评分途中到达的高优事项"));
    assertEquals(staleBatch, driver.openScore());
    driver.assertStrictlySerial();

    // Stale batch reply must be discarded because pool changed while it was in flight.
    staleBatch.replyScores(Map.of("first", ScoreSpec.of(92, 92)));
    assertNull(focus());

    var freshBatch = driver.requireOpenScore();
    assertEquals(Set.of("first", "second"), Set.copyOf(freshBatch.candidateIds()));
    freshBatch.replyScores(
        Map.of("first", ScoreSpec.of(35, 35), "second", ScoreSpec.of(80, 80)));
    assertEquals("second", focus());

    // Additional late reply on the obsolete batch has no effect.
    staleBatch.replyLateScores(Map.of("first", ScoreSpec.of(99, 99)));
    assertEquals("second", focus());

    driver.requireOpenWork("second").completeNotify("second", "高优已完成", "完成");
    driver.drainScores(Map.of("first", ScoreSpec.of(35, 35)));
    assertEquals("first", focus());
    driver.requireOpenWork("first").completeNotify("first", "先到项已完成", "完成");

    assertEquals(List.of("高优已完成", "先到项已完成"), actionValues());
    assertTrue(engine.settled());
  }
}
