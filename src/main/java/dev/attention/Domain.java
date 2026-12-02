package dev.attention;

import static dev.attention.Json.obj;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.*;
import java.util.*;

final class Domain {
  enum Mode {
    BOUNDARY,
    INTERRUPT
  }

  enum State {
    PENDING,
    READY,
    RUNNING,
    PAUSED,
    DONE,
    ATTACHED,
    EXPIRED,
    FAILED;

    boolean terminal() {
      return this == DONE || this == ATTACHED || this == EXPIRED || this == FAILED;
    }
  }

  record Profile(String goal, List<String> preferences, String zone) {
    Profile {
      Objects.requireNonNull(goal);
      preferences = preferences == null ? List.of() : List.copyOf(preferences);
      zone = zone == null ? "Asia/Shanghai" : zone;
      ZoneId.of(zone);
    }
  }

  record Times(Instant notBefore, Instant deadline, Instant expires, Instant blocksAt) {
    static final Times EMPTY = new Times(null, null, null, null);

    Times fill(Times other) {
      if (other == null) return this;
      return new Times(
          notBefore != null ? notBefore : other.notBefore,
          deadline != null ? deadline : other.deadline,
          expires != null ? expires : other.expires,
          blocksAt != null ? blocksAt : other.blocksAt);
    }
  }

  record Event(
      String id,
      String source,
      String type,
      String title,
      String text,
      Instant receivedAt,
      Times times,
      String replyTo,
      List<String> relatedIds,
      List<String> items,
      boolean isCritical) {
    Event(String id, String source, String type, String title, String text, Instant receivedAt,
          Times times, String replyTo, List<String> relatedIds, List<String> items) {
      this(id, source, type, title, text, receivedAt, times, replyTo, relatedIds, items, false);
    }

    Event {
      if (id == null || id.isBlank() || text == null || text.isBlank())
        throw new IllegalArgumentException("事件需要 ID 和正文");
      if (id.length() > 128) throw new IllegalArgumentException("事件 ID 过长");
      source = source == null ? "user" : source;
      type = type == null ? "message" : type;
      title = title == null ? "" : title;
      Objects.requireNonNull(receivedAt, "缺少接收时间");
      times = times == null ? Times.EMPTY : times;
      relatedIds = relatedIds == null ? List.of() : List.copyOf(relatedIds);
      items = items == null ? List.of() : List.copyOf(items);
      if (type.equals("checklist") && items.isEmpty())
        throw new IllegalArgumentException("清单需要至少一个项目");
    }

    Set<String> links() {
      var result = new LinkedHashSet<String>();
      if (replyTo != null) result.add(replyTo);
      result.addAll(relatedIds);
      result.remove(id);
      return result;
    }

    String brief() {
      String value = (title.isBlank() ? text : title).replaceAll("\\s+", " ").strip();
      return value.substring(
          0, value.offsetByCodePoints(0, Math.min(80, value.codePointCount(0, value.length()))));
    }
  }

  record Trend(Instant evaluatedAt, Instant validUntil, double importanceDrift, double urgencyDrift) {
    Trend {
      if (!validUntil.isAfter(evaluatedAt) || !Double.isFinite(importanceDrift)
          || !Double.isFinite(urgencyDrift)) throw new IllegalArgumentException("时间趋势无效");
    }
  }

  record Score(
      int importance,
      int urgency,
      String reason,
      Times times,
      List<String> nudgeTargets,
      boolean contextOnly,
      Trend trend) {
    Score(int importance, int urgency, String reason, Times times,
          List<String> nudgeTargets, boolean contextOnly) {
      this(importance, urgency, reason, times, nudgeTargets, contextOnly, null);
    }
    Score(int importance, int urgency, String reason, Times times) {
      this(importance, urgency, reason, times, List.of(), false);
    }

    Score {
      if (importance < 0
          || importance > 100
          || urgency < 0
          || urgency > 100
          || reason == null
          || reason.isBlank()) throw new IllegalArgumentException("评分超出范围或缺少依据");
      times = times == null ? Times.EMPTY : times;
      nudgeTargets = nudgeTargets == null ? List.of() : List.copyOf(nudgeTargets);
    }
  }

  record Points(
      int baseImportance,
      int baseUrgency,
      double importance,
      double urgency,
      double priority,
      int nudgeCount,
      double nudgeBonus,
      long nudgeSpanMs) {}

  record Pressure(int count, long spanMs) {}

  record Checkpoint(String completed, String remaining, String next) {
    Checkpoint {
      Objects.requireNonNull(completed);
      Objects.requireNonNull(remaining);
      Objects.requireNonNull(next);
    }
  }

  record Step(String eventId, String kind, int index, String value, Checkpoint checkpoint) {}

  record Action(
      String eventId,
      String key,
      String kind,
      String value,
      long elapsedMs,
      Instant at,
      long epoch) {}

  record Trace(
      long seq, Instant at, long elapsedMs, String kind, String eventId, ObjectNode data) {}

  static final class Task {
    static final Duration NUDGE_WINDOW = Duration.ofMinutes(30);
    final Event event;
    final Map<String, Instant> nudges = new LinkedHashMap<>();
    State state = State.PENDING;
    Score score;
    int revision;
    Checkpoint checkpoint;
    final List<Action> actions = new ArrayList<>();

    Task(Event event) {
      this.event = event;
    }

    Times times() {
      return event.times.fill(score == null ? null : score.times);
    }

    boolean available(Instant now) {
      return score != null && eligible(now);
    }

    boolean eligible(Instant now) {
      Times t = times();
      return !state.terminal() && !event.type.equals("nudge")
          && (t.notBefore == null || !now.isBefore(t.notBefore))
          && (t.expires == null || now.isBefore(t.expires));
    }

    Pressure pressure(Instant now) {
      Instant cutoff = now.minus(NUDGE_WINDOW);
      int count = 0;
      Instant first = null, last = null;
      for (Instant at : nudges.values()) {
        if (!at.isAfter(cutoff) || at.isAfter(now)) continue;
        count++;
        if (first == null || at.isBefore(first)) first = at;
        if (last == null || at.isAfter(last)) last = at;
      }
      return new Pressure(count, count < 2 ? 0 : Duration.between(first, last).toMillis());
    }

    Points points(Instant now) {
      if (score == null) return null;
      Times time = times();
      double i = score.importance;
      double u = score.urgency;
      var pressure = pressure(now);
      if (score.trend != null) {
        Trend trend = score.trend;
        Instant at = now.isAfter(trend.validUntil) ? trend.validUntil : now;
        double minutes = Math.max(0, Duration.between(trend.evaluatedAt, at).toMillis()) / 60_000d;
        i = Math.clamp(i + trend.importanceDrift * minutes, 0d, 100d);
        u = Math.clamp(u + trend.urgencyDrift * minutes, 0d, 100d);
        return new Points(score.importance, score.urgency, i, u, (i + u) / 2,
            pressure.count(), 0, pressure.spanMs());
      }
      if (time.deadline != null) u += (100 - u) * approach(now, time.deadline);
      if (time.blocksAt != null) i += (100 - i) * approach(now, time.blocksAt);
      int n = pressure.count();
      double increment =
          switch (n) {
            case 0 -> 0;
            case 1 -> 4;
            case 2 -> 28;
            default -> 40;
          };
      double bonus = Math.min(increment, Math.max(0, 96 - i));
      i += bonus;
      if (event.type.equals("background") && time.expires != null) {
        double duration = Math.max(1, Duration.between(event.receivedAt, time.expires).toMillis());
        double factor =
            Math.clamp(Duration.between(now, time.expires).toMillis() / duration, 0d, 1d);
        i *= factor;
        u *= factor;
        bonus *= factor;
      }
      return new Points(
          score.importance, score.urgency, i, u, (i + u) / 2, n, bonus, pressure.spanMs());
    }

    private static double approach(Instant now, Instant horizon) {
      return Math.clamp(1 - Duration.between(now, horizon).toMillis() / 600_000d, 0d, 1d);
    }

    ObjectNode row(Instant now) {
      String visibleState =
          score == null && state == State.PENDING
              ? "待评分"
              : state != State.RUNNING && !state.terminal() && !available(now)
                  ? "SCHEDULED"
                  : state.name();
      return obj(
          "id",
          event.id,
          "summary",
          event.brief(),
          "isCritical",
          event.isCritical(),
          "status",
          visibleState,
          "receivedAt",
          event.receivedAt,
          "times",
          times(),
          "scores",
          points(now),
          "trend",
          score == null ? null : score.trend());
    }

    ObjectNode progress() {
      return obj(
          "committedSteps",
          actions.size(),
          "totalSteps",
          Math.max(1, event.items.size()),
          "remaining",
          checkpoint == null ? event.brief() : checkpoint.remaining());
    }
  }
}
