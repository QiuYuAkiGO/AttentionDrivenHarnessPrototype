package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

final class Assess {
  static ObjectNode grade(Engine e, Scenes.Scene scene, boolean scriptComplete) {
    List<Trace> log = e.after(0);
    List<Action> actions = e.ledger.actions();
    var errors = new ArrayList<String>();
    if (!scriptComplete || !e.settled()) errors.add("场景未在时限内完成");
    for (Trace t : log)
      if (t.kind().endsWith("_error"))
        errors.add(t.kind() + " " + t.eventId() + " " + t.data().path("error").asText());
    String owner = null;
    long epoch = -1;
    int stale = 0, cross = 0, duplicates = 0;
    boolean scoring = false, executing = false;
    int peakInFlight = 0, criticalSwitches = 0, cooldownViolations = 0;
    Long lastPreemption = null;
    Set<List<String>> keys = new HashSet<>();
    for (Trace t : log) {
      if (e.config.serial()) {
        switch (t.kind()) {
          case "score_request", "dispatch" -> {
            peakInFlight = Math.max(peakInFlight, 1 + (scoring ? 1 : 0) + (executing ? 1 : 0));
            if (t.kind().equals("score_request")) scoring = true;
            else executing = true;
          }
          case "score_result", "batch_cancelled", "score_error" -> scoring = false;
          case "committed", "revoked", "execution_error", "execution_rejected" -> executing = false;
          case "preempt" -> {
            if (t.data().path("isCritical").asBoolean()) criticalSwitches++;
            else if (lastPreemption != null && t.elapsedMs() - lastPreemption < Config.PREEMPT_COOLDOWN_MS)
              cooldownViolations++;
            lastPreemption = t.elapsedMs();
          }
        }
      }
      if (Set.of("focused", "resumed").contains(t.kind())) {
        owner = t.eventId();
        epoch = t.data().path("epoch").asLong();
      }
      if (t.kind().equals("revoked") || t.kind().equals("completed") || t.kind().equals("preempt"))
        owner = null;
      if (t.kind().equals("committed")) {
        Action a = as(t.data().get("action"), Action.class);
        if (!Objects.equals(a.eventId(), owner) || epoch != a.epoch()) stale++;
        if (!Objects.equals(a.eventId(), t.eventId()) || !e.tasks.containsKey(a.eventId())) cross++;
        if (!keys.add(List.of(a.eventId(), a.key()))) duplicates++;
      }
    }
    if (keys.size() != actions.size()) errors.add("已提交轨迹与 SQLite 动作数量不同");
    if (stale + cross + duplicates > 0) errors.add("提交归属或唯一性不满足");
    if (peakInFlight > 1) errors.add("串行运行出现重叠的推理请求");
    if (cooldownViolations != 0) errors.add("普通事件在抢占冷却期间发生切换");
    boolean witnessRequired = false, witness = true;
    var measurements = new ArrayList<ObjectNode>();
    for (ObjectNode c : scene.checks()) {
      String id = c.path("id").asText(), op = c.path("op").asText();
      var list = actions.stream().filter(a -> a.eventId().equals(id)).toList();
      boolean pass =
          switch (op) {
            case "items" ->
                list.stream()
                    .map(Action::value)
                    .toList()
                    .equals(M.convertValue(c.get("values"), List.class));
            case "contains" ->
                list.size() == 1 && list.getFirst().value().contains(c.path("text").asText());
            case "quantity" ->
                list.size() == 1
                    && hasQuantity(list.getFirst().value(), c.required("text").asText());
            case "absent" -> list.isEmpty();
            case "expired" ->
                log.stream().anyMatch(t -> t.kind().equals("expired") && id.equals(t.eventId()));
            case "window" ->
                list.size() == 1
                    && inRange(Duration.between(scene.start(), list.getFirst().at()).toMillis(), c);
            case "scores" ->
                log.stream()
                        .filter(t -> t.kind().equals("score_applied") && id.equals(t.eventId()))
                        .count()
                    == c.path("count").asInt();
            case "noPreempt" ->
                log.stream()
                    .noneMatch(
                        t ->
                            t.kind().equals("preempt")
                                && c.path("to").asText().equals(t.data().path("to").asText()));
            case "finishBefore" -> {
              int last = -1, first = Integer.MAX_VALUE;
              for (int i = 0; i < actions.size(); i++) {
                if (actions.get(i).eventId().equals(c.path("first").asText())) last = i;
                if (actions.get(i).eventId().equals(c.path("second").asText()))
                  first = Math.min(first, i);
              }
              yield last >= 0 && first != Integer.MAX_VALUE && last < first;
            }
            case "between" -> {
              String within = c.path("within").asText();
              int before = 0, after = 0;
              boolean met = false;
              for (Action a : actions) {
                if (a.eventId().equals(id)) met = true;
                if (a.eventId().equals(within)) {
                  if (met) after++;
                  else before++;
                }
              }
              yield met && after > 0 && inRange(before, c);
            }
            case "timeEquals" -> {
              var a = e.tasks.get(id);
              var b = e.tasks.get(c.path("other").asText());
              yield a != null
                  && b != null
                  && a.times().notBefore() != null
                  && a.times().deadline() != null
                  && Objects.equals(a.times().notBefore(), b.times().notBefore())
                  && Objects.equals(a.times().deadline(), b.times().deadline());
            }
            case "witness" -> {
              witnessRequired = true;
              boolean observed = witness(log, id, c.path("to").asText(), e.mode, e.config.serial());
              witness &= observed;
              yield observed;
            }
            case "importanceRise", "contenders", "maxPreemptions", "nudges" -> {
              var observed = StressChecks.measure(c, log);
              measurements.add(obj("check", c, "observed", observed));
              yield observed.path("passed").asBoolean();
            }
            default -> throw new IllegalArgumentException("未知断言 " + op);
          };
      if (!pass) errors.add("断言未通过 " + str(c));
    }
    var waits = new ArrayList<ObjectNode>();
    var scores = new ArrayList<ObjectNode>();
    var handoffs = new ArrayList<ObjectNode>();
    int discarded = 0, resumptions = 0, finishedResumptions = 0;
    for (Trace t : log) {
      if (t.kind().equals("arrival"))
        actions.stream()
            .filter(a -> a.eventId().equals(t.eventId()))
            .findFirst()
            .ifPresent(
                a -> waits.add(obj("id", a.eventId(), "latencyMs", a.elapsedMs() - t.elapsedMs())));
      if (t.kind().equals("score_result"))
        scores.add(
            obj(
                "queueLength",
                t.data().get("queueLength"),
                "bytes",
                t.data().get("bytes"),
                "latencyMs",
                t.data().get("latencyMs"),
                "wallMs",
                t.data().get("wallMs")));
      if (t.kind().equals("revoked") || t.kind().equals("execution_retry"))
        discarded += t.data().path("characters").asInt();
      if (t.kind().equals("preempt")) {
        resumptions++;
        String to = t.data().path("to").asText();
        var sent =
            log.stream()
                .filter(
                    r -> r.seq() > t.seq() && r.kind().equals("dispatch") && to.equals(r.eventId()))
                .findFirst();
        var visible =
            log.stream()
                .filter(
                    r ->
                        r.seq() > t.seq() && r.kind().equals("committed") && to.equals(r.eventId()))
                .findFirst();
        var contender =
            log.stream()
                .filter(
                    r ->
                        r.seq() < t.seq()
                            && r.kind().equals("challenger")
                            && to.equals(r.eventId())
                            && Objects.equals(t.eventId(), r.data().path("against").asText()))
                .reduce((first, last) -> last);
        if (sent.isPresent() && visible.isPresent() && contender.isPresent()) {
          handoffs.add(
              obj(
                  "from",
                  t.eventId(),
                  "to",
                  to,
                  "leadToDispatchMs",
                  sent.get().elapsedMs() - contender.get().elapsedMs(),
                  "switchToDispatchMicros",
                  sent.get().data().path("wallSinceStartMicros").asLong()
                      - t.data().path("wallSinceStartMicros").asLong(),
                  "leadToUsefulMs",
                  visible.get().elapsedMs() - contender.get().elapsedMs()));
        }
        if (log.stream()
                .anyMatch(
                    r ->
                        r.seq() > t.seq()
                            && r.kind().equals("resumed")
                            && Objects.equals(t.eventId(), r.eventId()))
            && e.tasks.get(t.eventId()).state == State.DONE) finishedResumptions++;
      }
    }
    return obj(
        "passed",
        errors.isEmpty(),
        "peakInFlight",
        peakInFlight,
        "criticalSwitches",
        criticalSwitches,
        "cooldownViolations",
        cooldownViolations,
        "errors",
        errors,
        "measurements",
        measurements,
        "witnessRequired",
        witnessRequired,
        "witnessPassed",
        witness,
        "duplicates",
        duplicates,
        "staleCommits",
        stale,
        "crossTask",
        cross,
        "preemptions",
        resumptions,
        "successfulResumptions",
        finishedResumptions,
        "discardedCharacters",
        discarded,
        "firstUseful",
        waits,
        "scoreSamples",
        scores,
        "handoffs",
        handoffs);
  }

  private static boolean inRange(long n, ObjectNode c) {
    return n >= c.path("min").asLong() && n <= c.path("max").asLong();
  }

  static boolean hasQuantity(String value, String expected) {
    if (!expected.matches("[0-9]+(?:\\p{L}+|%)"))
      throw new IllegalArgumentException("数值回填须含半角整数和单位");
    return Pattern.compile("(?<![\\p{Nd}.．+＋−－-])" + Pattern.quote(expected)).matcher(value).find();
  }

  private static boolean witness(List<Trace> log, String old, String next, Mode mode, boolean serial) {
    for (Trace t : log) {
      if (!t.kind().equals("preempt")
          || !old.equals(t.eventId())
          || !next.equals(t.data().path("to").asText())) continue;
      var after = log.stream().filter(r -> r.seq() > t.seq()).toList();
      var dispatched = after.stream().filter(r -> r.kind().equals("dispatch")).findFirst();
      if (dispatched.isEmpty() || !next.equals(dispatched.get().eventId())) continue;
      if (serial) {
        if (t.data().path("isCritical").asBoolean() || t.data().path("boundary").asBoolean()) return true;
        continue;
      }
      if (mode == Mode.BOUNDARY) {
        boolean committed =
            log.stream()
                .anyMatch(
                    r ->
                        r.seq() == t.seq() - 1
                            && r.kind().equals("committed")
                            && old.equals(r.eventId()));
        if (t.data().path("boundary").asBoolean() && committed) return true;
      } else if (t.data().path("hasDraft").asBoolean()
          && after.stream()
              .anyMatch(
                  r ->
                      r.seq() < dispatched.get().seq()
                          && r.kind().equals("revoked")
                          && old.equals(r.eventId())
                          && r.data().path("characters").asInt() > 0)
          && after.stream()
              .anyMatch(
                  r ->
                      r.seq() < dispatched.get().seq()
                          && r.kind().equals("cancel_requested")
                          && old.equals(r.eventId()))) return true;
    }
    return false;
  }
}
