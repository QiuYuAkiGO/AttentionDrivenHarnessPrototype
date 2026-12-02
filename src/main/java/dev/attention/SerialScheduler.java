package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;

/** All transitions run under the engine lock. A batch occupies the same inference slot as a step. */
final class SerialScheduler {
  static final String BATCH_TRACE_ID = "serial-decision";
  private final Engine engine;
  private final Set<String> critical = new LinkedHashSet<>();
  private long version, nextBatch, cooldownUntil, comparedEpoch = -1, rejectedVersion = -1;
  private int comparedSteps, failures;
  private boolean dirty;
  private String trigger, deferred, correction;
  private Batch pending;

  private static final class Batch {
    final long id, version, epoch, elapsed, wall = System.nanoTime();
    final Instant asOf;
    final List<Task> tasks;
    final String trigger;
    ModelDriver.Call call;

    Batch(long id, long version, Engine e, List<Task> tasks, String trigger) {
      this.id = id;
      this.version = version;
      this.epoch = e.focusEpoch();
      this.elapsed = e.elapsed();
      this.asOf = e.now();
      this.tasks = tasks;
      this.trigger = trigger;
    }
  }

  SerialScheduler(Engine engine) {
    this.engine = engine;
  }

  void arrived(Task task) {
    version++;
    trigger = task.event.id();
    failures = 0;
    correction = null;
    dirty = true;
    if (task.event.isCritical()) {
      if (task.event.type().equals("nudge")) critical.addAll(task.event.links());
      else critical.add(trigger);
    }
  }

  boolean scoring() {
    return pending != null;
  }

  long cooldownRemaining() {
    return Math.max(0, cooldownUntil - engine.elapsed());
  }

  void cancel() {
    Batch batch = pending;
    pending = null;
    if (batch != null) {
      if (batch.call != null) batch.call.cancel();
      engine.log("batch_cancelled", BATCH_TRACE_ID, obj("revision", batch.id));
      dirty = true;
    }
  }

  void decide() {
    Task current = engine.focused();
    critical.removeIf(id -> !engine.tasks.containsKey(id) || engine.tasks.get(id).state.terminal());
    for (var iterator = critical.iterator(); iterator.hasNext();) {
      Task task = engine.tasks.get(iterator.next());
      if (!task.eligible(engine.now())) continue;
      iterator.remove();
      if (task == current) continue;
      cancel();
      switchTo(current, task, true, null);
      return;
    }
    if (engine.executing() || pending != null) return;

    List<Task> tasks = engine.tasks.values().stream().filter(t -> !t.state.terminal()).toList();
    if (tasks.isEmpty()) return;
    if (dirty || tasks.stream().anyMatch(this::needsScore)) {
      score(tasks);
      return;
    }
    if (current != null && !current.eligible(engine.now())) {
      engine.release("unavailable");
      current = null;
    }
    Task best = current;
    for (Task task : tasks) {
      if (!task.available(engine.now())) continue;
      if (best == null || task.points(engine.now()).priority() > best.points(engine.now()).priority())
        best = task;
    }
    if (current == null) {
      if (best != null) engine.acquire(best);
      return;
    }
    if (best != current) {
      double focusScore = current.points(engine.now()).priority();
      double lead = best.points(engine.now()).priority() - focusScore;
      double margin = Engine.SWITCH_MARGIN * Math.min(1, (100 - focusScore) / 30);
      if (lead > 0 && lead >= margin) {
        if (cooldownRemaining() > 0) {
          if (!best.event.id().equals(deferred)) {
            deferred = best.event.id();
            engine.log("cooldown_deferred", deferred,
                obj("against", current.event.id(), "remainingMs", cooldownRemaining(), "lead", lead));
          }
        } else if (rejectedVersion != version) {
          if (comparedEpoch != engine.focusEpoch() || comparedSteps != current.actions.size()) {
            score(tasks);
            return;
          }
          switchTo(current, best, false, lead);
          return;
        }
      }
    }
    engine.dispatch(current);
  }

  private boolean needsScore(Task t) {
    return t.score == null || (t.score.trend() != null
        && !engine.now().isBefore(t.score.trend().validUntil()));
  }

  private void switchTo(Task current, Task next, boolean urgent, Double lead) {
    if (current != null) {
      long previousRemaining = cooldownRemaining();
      cooldownUntil = engine.elapsed() + Config.PREEMPT_COOLDOWN_MS;
      engine.log("preempt", current.event.id(), obj("to", next.event.id(), "isCritical", urgent,
          "reason", urgent ? "critical" : "relative_priority", "lead", lead,
          "priorCooldownRemainingMs", previousRemaining, "cooldownUntilElapsedMs", cooldownUntil,
          "boundary", !engine.executing(), "committed", current.actions.size()));
      engine.release("preemption");
    }
    deferred = null;
    engine.acquire(next);
  }

  private void score(List<Task> tasks) {
    Batch batch = new Batch(++nextBatch, version, engine, tasks, trigger);
    pending = batch;
    dirty = false;
    var input = Requests.batchInput(engine, tasks);
    if (correction != null) input.put("validationError", correction);
    var body = Requests.serialWire(engine, Requests.BATCH_PROMPT, input, false);
    int bytes = str(body).getBytes(StandardCharsets.UTF_8).length;
    engine.log("score_request", BATCH_TRACE_ID, obj("revision", batch.id, "focusEpoch", batch.epoch,
        "poolVersion", version, "trigger", trigger, "queueLength", tasks.size(), "bytes", bytes, "body", body));
    if (engine.config.maxScoreBytes() > 0 && bytes > engine.config.maxScoreBytes()) {
      reject(batch, "评分批次超出容量 " + bytes + " 字节", false);
      return;
    }
    batch.call = engine.models.call(false, body, ignored -> {}, reply -> {
      synchronized (engine) {
        if (pending != batch) return;
        engine.log("score_result", BATCH_TRACE_ID, obj("revision", batch.id, "trigger", batch.trigger,
            "raw", reply.text(), "usage", reply.usage(), "reportedModel", reply.reportedModel(),
            "fingerprint", reply.fingerprint(), "bytes", bytes, "queueLength", tasks.size(),
            "wallMs", (System.nanoTime() - batch.wall) / 1_000_000, "latencyMs", engine.elapsed() - batch.elapsed));
        if (stale(batch)) {
          discard(batch);
          return;
        }
        Map<String, Score> scores;
        try {
          scores = Requests.batchScores(reply.text(), tasks, batch.asOf);
        } catch (RuntimeException ex) {
          reject(batch, ex.getMessage(), true);
          return;
        }
        if (scores.values().stream().anyMatch(s -> !engine.now().isBefore(s.trend().validUntil()))) {
          discard(batch);
          return;
        }
        apply(batch, scores);
        pending = null;
        comparedEpoch = engine.focusEpoch();
        comparedSteps = engine.focused() == null ? 0 : engine.focused().actions.size();
        failures = 0;
        correction = null;
        rejectedVersion = -1;
        engine.decide();
      }
    }, error -> {
      synchronized (engine) {
        if (pending != batch) return;
        if (stale(batch)) discard(batch);
        else reject(batch, error, false);
      }
    }, reason -> {
      synchronized (engine) {
        if (pending == batch) engine.log("score_retry", BATCH_TRACE_ID, obj("revision", batch.id, "reason", reason));
      }
    });
  }

  private boolean stale(Batch b) {
    return b.version != version || b.epoch != engine.focusEpoch()
        || b.tasks.stream().anyMatch(t -> t.state.terminal());
  }

  private void discard(Batch b) {
    engine.log("stale_score", BATCH_TRACE_ID, obj("revision", b.id));
    pending = null;
    dirty = true;
    engine.decide();
  }

  private void reject(Batch b, String error, boolean retryable) {
    pending = null;
    if (retryable && failures++ == 0) {
      dirty = true;
      correction = error;
      engine.log("score_retry", BATCH_TRACE_ID, obj("revision", b.id, "reason", error));
    } else {
      rejectedVersion = version;
      engine.log("score_error", BATCH_TRACE_ID, obj("revision", b.id, "error", error));
      for (Task task : b.tasks) {
        if (task.state.terminal() || !needsScore(task)) continue;
        if (task == engine.focused()) engine.release("scoring_failed");
        task.state = State.FAILED;
        engine.ledger.save(task);
      }
    }
    engine.decide();
  }

  private void apply(Batch b, Map<String, Score> scores) {
    var values = new LinkedHashMap<Task, Score>();
    var states = new LinkedHashMap<Task, State>();
    for (Task task : b.tasks) {
      Score value = scores.get(task.event.id());
      boolean context = value.contextOnly() && task != engine.focused() && task.actions.isEmpty()
          && Set.of("message", "background", "task").contains(task.event.type())
          && task.event.links().stream().anyMatch(engine.tasks::containsKey);
      State state = task.state;
      if (task.event.type().equals("nudge") || context) state = State.ATTACHED;
      else if (state == State.PENDING) state = State.READY;
      values.put(task, value);
      states.put(task, state);
    }
    engine.ledger.saveScores(values, states);
    for (Task task : b.tasks) {
      task.score = values.get(task);
      task.state = states.get(task);
      if (!task.event.type().equals("nudge") && !task.score.nudgeTargets().isEmpty())
        engine.registerNudges(task.event, task.score.nudgeTargets());
      engine.log("score_applied", task.event.id(), obj("revision", ++task.revision, "batchId", b.id,
          "trigger", b.trigger, "score", task.score, "state", task.state, "points", task.points(engine.now())));
    }
  }
}
