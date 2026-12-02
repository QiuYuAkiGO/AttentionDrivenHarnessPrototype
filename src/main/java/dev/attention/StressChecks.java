package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;

/** Observations derived from the audit log after a run. */
final class StressChecks {
  static ObjectNode measure(ObjectNode check, List<Trace> log) {
    return switch (check.path("op").asText()) {
      case "importanceRise" -> importanceRise(check, log);
      case "contenders" -> contenders(check, log);
      case "nudges" -> nudges(check, log);
      case "maxPreemptions" -> {
        int limit = check.required("max").asInt(-1);
        if (limit < 0) throw new IllegalArgumentException("抢占上限须为非负整数");
        long count = log.stream().filter(t -> t.kind().equals("preempt")).count();
        yield obj("actual", count, "passed", count <= limit);
      }
      default -> throw new IllegalArgumentException("未知断言 " + check.path("op").asText());
    };
  }

  private static ObjectNode importanceRise(ObjectNode check, List<Trace> log) {
    String target = check.required("id").asText(), trigger = check.required("by").asText();
    int min = check.required("min").asInt(-1);
    if (target.equals(trigger) || min < 1 || min > 100)
      throw new IllegalArgumentException("重要度重评需要另一条触发消息和有效的最小增幅");
    boolean arrived = false;
    Integer before = null, after = null, revision = null;
    for (var t : log) {
      if (t.kind().equals("arrival") && trigger.equals(t.eventId()))
        arrived = as(t.data().required("event"), Event.class).links().contains(target);
      if (!target.equals(t.eventId())) continue;
      if (arrived
          && t.kind().equals("score_request")
          && trigger.equals(t.data().path("trigger").asText()))
        revision = t.data().required("revision").intValue();
      if (!t.kind().equals("score_applied")) continue;
      int importance = t.data().required("score").required("importance").intValue();
      if (arrived && t.data().has("batchId") && trigger.equals(t.data().path("trigger").asText()))
        revision = t.data().required("revision").intValue();
      if (!arrived) before = importance;
      else if (revision != null && t.data().required("revision").intValue() == revision) {
        after = importance;
        break;
      }
    }
    Integer delta = before == null || after == null ? null : after - before;
    return obj(
        "before",
        before,
        "after",
        after,
        "revision",
        revision,
        "actual",
        delta,
        "passed",
        delta != null && delta >= min);
  }

  private static ObjectNode nudges(ObjectNode check, List<Trace> log) {
    String target = check.required("id").asText();
    int count = check.required("count").asInt(-1);
    if (count < 0) throw new IllegalArgumentException("催促来源数须为非负整数");
    var triggers = new LinkedHashSet<String>();
    for (var t : log) {
      if (!t.kind().equals("nudge_applied") || !target.equals(t.eventId())) continue;
      String trigger = t.data().path("trigger").asText("");
      if (!trigger.isEmpty()) triggers.add(trigger);
    }
    return obj(
        "actual",
        triggers.size(),
        "triggers",
        List.copyOf(triggers),
        "passed",
        triggers.size() == count);
  }

  private static ObjectNode contenders(ObjectNode check, List<Trace> log) {
    var ids = new LinkedHashSet<String>();
    for (var id : check.required("ids")) ids.add(id.asText());
    int min = check.required("min").asInt(-1);
    if (min < 1 || min > ids.size()) throw new IllegalArgumentException("同时可执行数超出候选数");
    var live = new LinkedHashMap<String, Task>();
    var peak = List.<String>of();
    for (var t : log) {
      if (ids.contains(t.eventId())) {
        switch (t.kind()) {
          case "arrival" ->
              live.put(t.eventId(), new Task(as(t.data().required("event"), Event.class)));
          case "score_applied" -> {
            if ("ATTACHED".equals(t.data().path("state").asText())) live.remove(t.eventId());
            else {
              var task = live.get(t.eventId());
              if (task != null) task.score = as(t.data().required("score"), Score.class);
            }
          }
          case "committed" -> {
            var task = live.get(t.eventId());
            if (task != null) {
              task.actions.add(as(t.data().required("action"), Action.class));
              if (task.actions.size() >= Math.max(1, task.event.items().size()))
                live.remove(t.eventId());
            }
          }
          case "attached", "completed", "expired", "execution_error" -> live.remove(t.eventId());
          default -> {}
        }
      }
      var eligible =
          live.values().stream()
              .filter(task -> task.available(t.at()))
              .filter(
                  task -> task.times().expires() == null || t.at().isBefore(task.times().expires()))
              .map(task -> task.event.id())
              .toList();
      if (eligible.size() > peak.size()) peak = eligible;
    }
    return obj("actual", peak.size(), "idsAtPeak", peak, "passed", peak.size() >= min);
  }

  private StressChecks() {}
}
