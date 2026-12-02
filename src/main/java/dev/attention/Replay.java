package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.*;
import java.util.*;
import java.util.function.Consumer;

final class Replay {
  static ObjectNode run(Config config, Mode mode, Scenes.Case question, Path directory)
      throws Exception {
    var grades = new ArrayList<ObjectNode>();
    int i = 0;
    for (var scene : question.variants()) {
      var dir = directory.resolve("variant-" + (++i));
      try (var engine =
          new Engine(config, mode, scene.user(), scene.start(), new Ledger(dir), config.driver())) {
        var script = new Scenes.Script(scene);
        script.pump(engine);
        boolean cloud = config.provider().equals("cloud");
        long wall = System.nanoTime();
        long limit = (cloud ? 100_000L : 30_000L) + config.holdMs();
        while (!(script.done() && engine.settled()) && engine.elapsed() < limit) {
          if (cloud) Thread.sleep(20);
          long current = System.nanoTime(), delta = cloud ? (current - wall) / 1_000_000 : 25;
          wall = cloud ? wall + delta * 1_000_000 : current;
          engine.tick(delta);
          script.pump(engine);
          if (!script.done() && engine.settled()) break;
        }
        var result = Assess.grade(engine, scene, script.done());
        grades.add(result);
        engine.export(dir);
        Json.write(dir.resolve("grade.json"), result);
      }
    }
    var result =
        obj(
            "id",
            question.id(),
            "title",
            question.title(),
            "mode",
            mode,
            "provider",
            config.provider(),
            "profile",
            config.profile(),
            "holdMs",
            config.holdMs(),
            "passed",
            grades.stream().allMatch(g -> g.path("passed").asBoolean()),
            "variants",
            grades);
    Json.write(directory.resolve("result.json"), result);
    return result;
  }

  /**
   * Reuses observed arrivals, business-clock jumps and score availability on a common logical
   * timeline.
   */
  static ObjectNode recording(Config config, Path input, Path output, Mode mode) throws Exception {
    List<Trace> log;
    try (var lines = Files.lines(input)) {
      log = lines.map(s -> as(parse(s), Trace.class)).toList();
    }
    Trace header = log.getFirst();
    var timeline =
        log.stream()
            .filter(t -> t.kind().equals("arrival") || t.kind().equals("clock_jump"))
            .iterator();
    var driver = new Tape(log);
    try (var e =
        new Engine(
            config,
            mode,
            as(header.data().get("user"), Profile.class),
            header.at(),
            new Ledger(output),
            driver)) {
      Trace next = timeline.hasNext() ? timeline.next() : null;
      int ticks = 0;
      while (ticks++ < 100_000) {
        while (next != null && next.elapsedMs() <= e.elapsed()) {
          if (next.kind().equals("clock_jump")) e.jump(next.data().path("millis").asLong());
          else e.arrive(as(next.data().get("event"), Event.class));
          next = timeline.hasNext() ? timeline.next() : null;
        }
        e.tick(0);
        if (next == null && e.settled()) break;
        long target = e.elapsed() + 25;
        if (next != null) target = Math.min(target, next.elapsedMs());
        Long ready = driver.nextReady(e.elapsed());
        if (ready != null) target = Math.min(target, ready);
        e.tick(target - e.elapsed());
      }
      e.export(output);
      var expected = readyTimes(log);
      var actual = readyTimes(e.after(0));
      var switches = new ArrayList<ObjectNode>();
      var actions = e.ledger.actions();
      int discarded = 0;
      for (Trace t : e.after(0)) {
        if (t.kind().equals("revoked")) discarded += t.data().path("characters").asInt();
        if (!t.kind().equals("preempt")) continue;
        String to = t.data().path("to").asText();
        var committed =
            actions.stream()
                .filter(a -> a.eventId().equals(to) && a.elapsedMs() >= t.elapsedMs())
                .findFirst();
        switches.add(
            obj(
                "from",
                t.eventId(),
                "to",
                to,
                "switchedAtMs",
                t.elapsedMs(),
                "draft",
                t.data().path("hasDraft"),
                "firstUsefulAtMs",
                committed.map(Action::elapsedMs).orElse(null)));
      }
      var result =
          obj(
              "mode",
              mode,
              "sourceProvider",
              header.data().path("provider"),
              "profile",
              config.profile(),
              "holdMs",
              config.holdMs(),
              "sourceTraceSha256",
              hash(Files.readAllBytes(input)),
              "scoreScheduleMatched",
              actual.equals(expected),
              "comparable",
              e.settled() && expected.equals(actual) && driver.missing.isEmpty(),
              "missing",
              driver.missing,
              "scoreReadyMs",
              actual,
              "switches",
              switches,
              "discardedCharacters",
              discarded,
              "actions",
              actions);
      Json.write(output.resolve("result.json"), result);
      return result;
    }
  }

  private static Map<String, Long> readyTimes(List<Trace> log) {
    var result = new TreeMap<String, Long>();
    for (Trace row : log)
      if (row.kind().equals("score_result"))
        result.put(row.eventId() + "/" + row.data().path("revision").asInt(), row.elapsedMs());
    return result;
  }

  private static final class Tape extends MockModels {
    final Map<String, Map<Integer, Trace>> responses = new HashMap<>();
    final Map<String, Integer> revisions = new HashMap<>();
    final NavigableSet<Long> readiness = new TreeSet<>();
    final Set<Integer> cancelledBatches = new HashSet<>();
    final List<String> missing = new ArrayList<>();

    private record RecordedStep(String text, long firstMs, long durationMs) {}

    final Map<String, RecordedStep> steps = new HashMap<>();

    Tape(List<Trace> log) {
      var dispatched = new HashMap<String, Trace>();
      var firstChunk = new HashMap<String, Long>();
      for (Trace t : log) {
        if (t.kind().equals("batch_cancelled")) cancelledBatches.add(t.data().path("revision").asInt());
        if (t.kind().equals("score_result")) {
          responses
              .computeIfAbsent(t.eventId(), key -> new HashMap<>())
              .put(t.data().path("revision").asInt(), t);
          readiness.add(t.elapsedMs());
        }
        if (t.kind().equals("dispatch")) {
          dispatched.put(t.eventId(), t);
          firstChunk.remove(t.eventId());
        }
        if (t.kind().equals("draft_started")) firstChunk.putIfAbsent(t.eventId(), t.elapsedMs());
        if (t.kind().equals("committed")) {
          Trace start = dispatched.get(t.eventId());
          if (start == null) throw new IllegalArgumentException("录制缺少执行请求");
          int index = start.data().path("step").asInt();
          var action = as(t.data().get("action"), Action.class);
          var step =
              new Step(
                  t.eventId(),
                  action.kind(),
                  index,
                  action.value(),
                  as(t.data().get("checkpoint"), Checkpoint.class));
          long duration = Math.max(1, t.elapsedMs() - start.elapsedMs());
          long first =
              Math.clamp(
                  firstChunk.getOrDefault(t.eventId(), t.elapsedMs()) - start.elapsedMs(),
                  0L,
                  duration);
          steps.put(t.eventId() + "/" + index, new RecordedStep(str(step), first, duration));
        }
      }
    }

    Long nextReady(long time) {
      Long score = readiness.higher(time), job = nextJob();
      if (job == null || job <= time) return score;
      return score == null ? job : Math.min(score, job);
    }

    public Call request(
        boolean stream,
        ObjectNode wire,
        Consumer<String> chunk,
        Consumer<Reply> done,
        Consumer<String> failed) {
      if (stream) {
        var subject = Requests.input(wire);
        String key =
            subject.path("event").path("id").asText() + "/" + subject.path("committed").size();
        var step = steps.get(key);
        if (step == null) {
          missing.add("step:" + key);
          at(now, () -> failed.accept("录制缺少完整步骤 " + key));
          return () -> {};
        }
        boolean[] cancelled = {false};
        for (int i = 0; i < 4; i++) {
          String part =
              step.text.substring(i * step.text.length() / 4, (i + 1) * step.text.length() / 4);
          long offset = step.firstMs + (step.durationMs - step.firstMs) * i / 4;
          at(
              now + offset,
              () -> {
                if (!cancelled[0]) chunk.accept(part);
              });
        }
        at(
            now + step.durationMs,
            () -> {
              if (!cancelled[0]) done.accept(new Reply(step.text, null));
            });
        return () -> cancelled[0] = true;
      }
      var input = Requests.input(wire);
      String id = input.has("candidates") ? SerialScheduler.BATCH_TRACE_ID : input.path("target").path("id").asText();
      int revision = revisions.merge(id, 1, Integer::sum);
      Trace recorded = responses.getOrDefault(id, Map.of()).get(revision);
      if (recorded == null) {
        if (input.has("candidates") && cancelledBatches.contains(revision)) return () -> {};
        missing.add(id + "/" + revision);
        at(now, () -> failed.accept("缺少录制评分"));
        return () -> {};
      }
      boolean[] cancelled = {false};
      at(recorded.elapsedMs(), () -> {
        if (!cancelled[0]) done.accept(new Reply(recorded.data().path("raw").asText(), recorded.data().get("usage")));
      });
      return () -> cancelled[0] = true;
    }
  }
}
