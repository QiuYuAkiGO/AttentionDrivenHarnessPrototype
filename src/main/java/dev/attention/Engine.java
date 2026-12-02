package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;

final class Engine implements AutoCloseable {
  static final int SWITCH_MARGIN = 10, IMMEDIATE_MARGIN = 25;
  final Config config;
  final Mode mode;
  final Profile user;
  final Instant start;
  final Ledger ledger;
  final ModelDriver models;
  final LinkedHashMap<String, Task> tasks = new LinkedHashMap<>();
  final List<Trace> trace = new ArrayList<>();
  private final Map<String, ModelDriver.Call> pending = new HashMap<>();
  private String focus, challenger;
  private final long startedNanos = System.nanoTime();
  private long epoch, eligibleSince, elapsed;
  private Instant now;
  private boolean closed;
  private Invocation active;
  private final SerialScheduler serial;

  private static final class Invocation {
    final Task task;
    final long epoch;
    final StringBuilder draft = new StringBuilder();
    boolean began;
    ModelDriver.Call call;

    Invocation(Task task, long epoch) {
      this.task = task;
      this.epoch = epoch;
    }
  }

  Engine(Config config, Mode mode, Profile user, Instant start, Ledger ledger, ModelDriver models) {
    this.config = config;
    this.mode = config.serial() ? Mode.BOUNDARY : mode;
    this.user = user;
    this.start = start;
    this.now = start;
    this.ledger = ledger;
    this.models = models;
    this.serial = config.serial() ? new SerialScheduler(this) : null;
    log(
        "run_started",
        null,
        obj(
            "mode",
            this.mode,
            "user",
            user,
            "provider",
            config.provider(),
            "profile",
            config.profile(),
            "holdMs",
            config.holdMs()));
  }

  void log(String kind, String id, ObjectNode data) {
    data.put("wallSinceStartMicros", (System.nanoTime() - startedNanos) / 1000);
    var entry = new Trace(trace.size() + 1L, now, elapsed, kind, id, data);
    ledger.log(entry);
    trace.add(entry);
  }

  synchronized Instant now() {
    return now;
  }

  synchronized long elapsed() {
    return elapsed;
  }

  synchronized List<Trace> after(long seq) {
    return List.copyOf(trace.subList((int) Math.clamp(seq, 0L, (long) trace.size()), trace.size()));
  }

  synchronized void arrive(Event event) {
    ensureOpen();
    if (event.receivedAt().isAfter(now)) throw new IllegalArgumentException("事件接收时间晚于现场时刻");
    Task existing = tasks.get(event.id());
    if (existing != null) {
      if (!existing.event.equals(event)) throw new IllegalArgumentException("重复 ID 对应不同事件");
      log("redelivery", event.id(), obj());
      return;
    }
    Task added = new Task(event);
    ledger.add(added);
    tasks.put(event.id(), added);
    log("arrival", event.id(), obj("event", event));
    if (serial != null) {
      if (event.type().equals("nudge")) registerNudges(event, event.links());
      serial.arrived(added);
      decide();
      return;
    }
    var targets = new ArrayList<Task>();
    targets.add(added);
    for (String id : event.links()) {
      Task other = tasks.get(id);
      if (other != null && !other.state.terminal()) targets.add(other);
    }
    // Capture every view before dispatching any inference from this trigger.
    var requests =
        targets.stream().map(t -> Requests.snapshot(tasks, t, event, focus, now, user)).toList();
    if (event.type().equals("nudge")) registerNudges(event, event.links());
    for (int i = 0; i < targets.size(); i++) score(targets.get(i), requests.get(i), event.id());
    decide();
  }

  /** Only the source event's explicit, already-arrived targets can receive its pressure. */
  boolean registerNudges(Event source, Collection<String> proposed) {
    boolean linked = false;
    for (String id : source.links()) {
      Task target = tasks.get(id);
      if (!proposed.contains(id) || target == null || target.event.type().equals("nudge")) continue;
      linked = true;
      if (target.state.terminal()
          || target.nudges.containsKey(source.id())
          || !ledger.addNudge(id, source)) continue;
      var before = target.points(now);
      target.nudges.put(source.id(), source.receivedAt());
      var pressure = target.pressure(now);
      log(
          "nudge_applied",
          id,
          obj(
              "trigger",
              source.id(),
              "receivedAt",
              source.receivedAt(),
              "count",
              pressure.count(),
              "nudgeSpanMs",
              pressure.spanMs(),
              "before",
              before,
              "after",
              target.points(now),
              "focus",
              focus));
    }
    return linked;
  }

  private void score(Task task, Requests.ScoreRequest view, String trigger) {
    int revision = ++task.revision;
    String id = task.event.id(), key = id + "/" + revision;
    var endpoint = config.scorer();
    var body =
        Requests.wire(endpoint.model(), Requests.SCORE_PROMPT, view, false, endpoint.deepseek());
    int bytes = str(body).getBytes(StandardCharsets.UTF_8).length;
    var meta =
        obj(
            "revision",
            revision,
            "trigger",
            trigger,
            "queueLength",
            view.queue().size(),
            "bytes",
            bytes,
            "body",
            body);
    log("score_request", id, meta);
    if (config.maxScoreBytes() > 0 && bytes > config.maxScoreBytes()) {
      scoringError(task, revision, "容量超限 " + bytes + " 字节，队列 " + view.queue().size());
      return;
    }
    long sent = System.nanoTime(), atElapsed = elapsed;
    pending.put(key, () -> {});
    ModelDriver.Call call =
        models.call(
            false,
            body,
            ignored -> {},
            reply -> {
              synchronized (this) {
                if (closed) return;
                pending.remove(key);
                log(
                    "score_result",
                    id,
                    obj(
                        "revision",
                        revision,
                        "trigger",
                        trigger,
                        "raw",
                        reply.text(),
                        "usage",
                        reply.usage(),
                        "latencyMs",
                        elapsed - atElapsed,
                        "wallMs",
                        (System.nanoTime() - sent) / 1_000_000,
                        "queueLength",
                        view.queue().size(),
                        "bytes",
                        bytes,
                        "reportedModel",
                        reply.reportedModel(),
                        "fingerprint",
                        reply.fingerprint()));
                if (task.revision != revision || task.state.terminal()) {
                  log("stale_score", id, obj("revision", revision));
                  return;
                }
                try {
                  task.score = Requests.score(reply.text(), task.event);
                } catch (RuntimeException ex) {
                  scoringError(task, revision, ex.getMessage());
                  return;
                }
                boolean typed = task.event.type().equals("nudge");
                boolean linkedNudge =
                    !typed && registerNudges(task.event, task.score.nudgeTargets());
                boolean attached =
                    typed
                        || (linkedNudge
                            && task.score.contextOnly()
                            && task.actions.isEmpty()
                            && Set.of("message", "background", "task").contains(task.event.type()));
                if (attached) task.state = State.ATTACHED;
                else if (task.state == State.PENDING) task.state = State.READY;
                ledger.save(task);
                log(
                    "score_applied",
                    id,
                    obj(
                        "revision",
                        revision,
                        "score",
                        task.score,
                        "state",
                        task.state,
                        "points",
                        task.points(now),
                        "focus",
                        focus,
                        "focusPoints",
                        focus == null ? null : tasks.get(focus).points(now)));
                if (attached) log("attached", id, obj("links", task.event.links()));
                decide();
              }
            },
            error -> {
              synchronized (this) {
                if (!closed) {
                  pending.remove(key);
                  String reason =
                      error.toLowerCase(Locale.ROOT).contains("context")
                          ? "上下文容量错误，队列 " + view.queue().size() + "，输入 " + bytes + " 字节。" + error
                          : error;
                  scoringError(task, revision, reason);
                }
              }
            },
            reason -> {
              synchronized (this) {
                if (!closed)
                  log("score_retry", id, obj("revision", revision, "reason", reason, "attempt", 2));
              }
            });
    if (pending.containsKey(key)) pending.put(key, call);
  }

  private void scoringError(Task t, int rev, String error) {
    log("score_error", t.event.id(), obj("revision", rev, "error", error));
    if (t.revision == rev && t.score == null && !t.state.terminal()) {
      t.state = State.FAILED;
      ledger.save(t);
    }
    decide();
  }

  synchronized void tick(long millis) {
    ensureOpen();
    if (millis < 0) throw new IllegalArgumentException("时钟不能倒退");
    elapsed += millis;
    now = now.plusMillis(millis);
    models.setTime(elapsed);
    decide();
    models.advance(elapsed);
    decide();
  }

  synchronized void jump(long millis) {
    ensureOpen();
    if (millis < 0) throw new IllegalArgumentException("时钟不能倒退");
    now = now.plusMillis(millis);
    log("clock_jump", null, obj("millis", millis));
    decide();
  }

  Task focused() {
    return tasks.get(focus);
  }

  boolean executing() {
    return active != null;
  }

  long focusEpoch() {
    return epoch;
  }

  void decide() {
    if (closed) return;
    for (Task t : tasks.values()) {
      Instant expiry = t.times().expires();
      if (!t.state.terminal() && expiry != null && !now.isBefore(expiry)) {
        if (t.event.id().equals(focus)) release("expired");
        t.state = State.EXPIRED;
        ledger.save(t);
        log("expired", t.event.id(), obj());
      }
    }
    if (serial != null) {
      serial.decide();
      return;
    }
    Task current = tasks.get(focus), best = null;
    for (Task candidate : tasks.values()) {
      if (candidate.available(now)
          && (best == null || candidate.points(now).priority() > best.points(now).priority()))
        best = candidate;
    }
    if (current != null && !current.available(now)) {
      release("unavailable");
      current = null;
    }
    if (best == null) return;
    if (current == null) {
      acquire(best);
      return;
    }
    var bestPoints = best.points(now);
    double currentPriority = current.points(now).priority();
    double lead = bestPoints.priority() - currentPriority;
    // Keep the original gaps below 70. Above 70 compare against the remaining score range.
    double scale = Math.min(1, (100 - currentPriority) / 30);
    double margin = SWITCH_MARGIN * scale;
    boolean strongEvidence =
        bestPoints.nudgeCount() >= 2
            || (bestPoints.baseImportance() >= 95 && bestPoints.baseUrgency() >= 95);
    double immediate = (strongEvidence ? 15 : IMMEDIATE_MARGIN) * scale;
    if (current == best || lead <= 0 || lead < margin) challenger = null;
    else {
      if (!best.event.id().equals(challenger)) {
        challenger = best.event.id();
        eligibleSince = elapsed;
        log(
            "challenger",
            challenger,
            obj(
                "against",
                focus,
                "lead",
                lead,
                "margin",
                margin,
                "immediate",
                immediate,
                "holdMs",
                config.holdMs()));
      }
      // Distinct received notices can demonstrate persistent demand before the score clears the
      // margin.
      boolean sustainedNudges =
          bestPoints.nudgeCount() >= 2 && bestPoints.nudgeSpanMs() >= config.holdMs();
      if ((lead >= immediate || sustainedNudges || elapsed - eligibleSince >= config.holdMs())
          && (mode == Mode.INTERRUPT || active == null)) {
        log(
            "preempt",
            current.event.id(),
            obj(
                "to",
                best.event.id(),
                "lead",
                lead,
                "margin",
                margin,
                "immediate",
                immediate,
                "heldMs",
                elapsed - eligibleSince,
                "reason",
                lead >= immediate
                    ? "clear_lead"
                    : sustainedNudges ? "sustained_nudges" : "sustained_lead",
                "nudgeSpanMs",
                bestPoints.nudgeSpanMs(),
                "boundary",
                active == null,
                "hasDraft",
                active != null && !active.draft.isEmpty(),
                "committed",
                current.actions.size()));
        release("preemption");
        acquire(best);
        return;
      }
    }
    if (active == null) dispatch(current);
  }

  void acquire(Task task) {
    boolean resumed = task.state == State.PAUSED;
    if (resumed) ledger.restore(task);
    focus = task.event.id();
    challenger = null;
    task.state = State.RUNNING;
    ledger.focus(focus, ++epoch);
    ledger.save(task);
    log(
        resumed ? "resumed" : "focused",
        focus,
        obj("epoch", epoch, "committed", task.actions.size()));
    dispatch(task);
  }

  void release(String reason) {
    if (focus == null) return;
    Task task = tasks.get(focus);
    String previous = focus;
    var old = active;
    active = null;
    focus = null;
    challenger = null;
    ledger.focus(null, ++epoch);
    if (task.state == State.RUNNING) {
      task.state = State.PAUSED;
      ledger.save(task);
    }
    if (old != null) {
      log(
          "revoked",
          previous,
          obj(
              "epoch",
              old.epoch,
              "reason",
              reason,
              "draft",
              old.draft.toString(),
              "characters",
              old.draft.length()));
      long began = System.nanoTime();
      if (old.call != null) old.call.cancel();
      log(
          "cancel_requested",
          previous,
          obj("epoch", old.epoch, "clientMicros", (System.nanoTime() - began) / 1000));
    }
  }

  void dispatch(Task task) {
    dispatch(task, null);
  }

  private void dispatch(Task task, String correction) {
    var invocation = new Invocation(task, epoch);
    active = invocation;
    var data =
        obj(
            "user",
            user,
            "asOf",
            now,
            "event",
            task.event,
            "updates",
            tasks.values().stream()
                .map(t -> t.event)
                .filter(e -> e.links().contains(task.event.id()))
                .sorted(Comparator.comparing(Event::receivedAt))
                .map(
                    e ->
                        obj(
                            "id",
                            e.id(),
                            "source",
                            e.source(),
                            "text",
                            e.text(),
                            "receivedAt",
                            e.receivedAt()))
                .toList(),
            "times",
            task.times(),
            "checkpoint",
            task.checkpoint,
            "committed",
            List.copyOf(task.actions));
    if (serial != null) {
      int next = task.actions.size();
      data.set("nextAction", task.event.type().equals("checklist")
          ? obj("eventId", task.event.id(), "kind", "append", "index", next, "value", task.event.items().get(next))
          : obj("eventId", task.event.id(), "kind", "notify", "index", 0));
      if (correction != null) data.put("validationError", correction);
    }
    var endpoint = config.executor();
    var body = serial != null
        ? Requests.serialWire(this, Requests.EXEC_PROMPT
            + "\n严格按 nextAction 的 eventId、kind、index 和已有的 value 输出本步动作。"
            + "共享现场包含其他任务的动作，本步索引只属于当前任务。对通知按原请求使用指定的回执文字。", data, true)
        : Requests.wire(endpoint.model(), Requests.EXEC_PROMPT, data, true, endpoint.deepseek());
    log(
        "dispatch",
        task.event.id(),
        obj("epoch", epoch, "step", task.actions.size(), "body", body));
    invocation.call =
        models.call(
            true,
            body,
            piece -> {
              synchronized (this) {
                if (closed || active != invocation) return;
                boolean first = invocation.draft.isEmpty();
                invocation.draft.append(piece);
                if (first)
                  log(
                      invocation.began ? "draft_restarted" : "draft_started",
                      task.event.id(),
                      obj("epoch", invocation.epoch, "step", task.actions.size()));
                invocation.began = true;
              }
            },
            reply -> {
              synchronized (this) {
                if (closed) return;
                if (active != invocation) {
                  log("late_output", task.event.id(), obj("epoch", invocation.epoch));
                  return;
                }
                Step step;
                try {
                  step = Requests.step(reply.text());
                  validate(task, step);
                } catch (RuntimeException ex) {
                  if (serial != null && correction == null) {
                    active = null;
                    log("execution_rejected", task.event.id(),
                        obj("epoch", invocation.epoch, "reason", ex.getMessage(), "raw", reply.text()));
                    dispatch(task, ex.getMessage());
                    return;
                  }
                  fail(invocation, ex.getMessage());
                  return;
                }
                boolean list = task.event.type().equals("checklist");
                State next =
                    !list || task.actions.size() + 1 == task.event.items().size()
                        ? State.DONE
                        : State.RUNNING;
                String key = list ? "item:" + step.index() : "message";
                var action =
                    new Action(
                        task.event.id(),
                        key,
                        step.kind(),
                        step.value(),
                        elapsed,
                        now,
                        invocation.epoch);
                Ledger.Result result = ledger.commit(action, step.checkpoint(), next);
                if (result != Ledger.Result.COMMITTED) {
                  fail(invocation, "事务拒绝 " + result);
                  return;
                }
                active = null;
                task.state = next;
                task.checkpoint = step.checkpoint();
                task.actions.add(action);
                log(
                    "committed",
                    task.event.id(),
                    obj(
                        "action",
                        action,
                        "checkpoint",
                        task.checkpoint,
                        "usage",
                        reply.usage(),
                        "reportedModel",
                        reply.reportedModel(),
                        "fingerprint",
                        reply.fingerprint()));
                if (task.state == State.DONE) {
                  log("completed", task.event.id(), obj());
                  release("completed");
                }
                decide();
              }
            },
            error -> {
              synchronized (this) {
                if (!closed && active == invocation) fail(invocation, error);
              }
            },
            reason -> {
              synchronized (this) {
                if (!closed && active == invocation) {
                  log(
                      "execution_retry",
                      task.event.id(),
                      obj(
                          "reason",
                          reason,
                          "attempt",
                          2,
                          "characters",
                          invocation.draft.length(),
                          "draft",
                          invocation.draft.toString()));
                  invocation.draft.setLength(0);
                }
              }
            });
  }

  private void validate(Task task, Step step) {
    if (!task.event.id().equals(step.eventId())
        || step.value() == null
        || step.value().isBlank()
        || step.checkpoint() == null) throw new IllegalArgumentException("动作归属或内容无效");
    if (task.event.type().equals("checklist")) {
      int expected = task.actions.size();
      if (!"append".equals(step.kind())
          || step.index() != expected
          || !task.event.items().get(expected).equals(step.value()))
        throw new IllegalArgumentException("清单动作与下一个待办不匹配");
    } else if (!"notify".equals(step.kind()) || step.index() != 0)
      throw new IllegalArgumentException("消息动作无效");
  }

  private void fail(Invocation invocation, String error) {
    active = null;
    invocation.task.state = State.FAILED;
    ledger.save(invocation.task);
    log("execution_error", invocation.task.event.id(), obj("error", error));
    release("failed");
    decide();
  }

  synchronized boolean settled() {
    return pending.isEmpty()
        && (serial == null || !serial.scoring())
        && active == null
        && tasks.values().stream().allMatch(t -> t.state.terminal());
  }

  synchronized ObjectNode state() {
    return obj(
        "mode",
        mode,
        "provider",
        config.provider(),
        "profile",
        config.profile(),
        "holdMs",
        config.holdMs(),
        "cooldownRemainingMs",
        serial == null ? 0 : serial.cooldownRemaining(),
        "asOf",
        now,
        "elapsedMs",
        elapsed,
        "focus",
        focus,
        "epoch",
        epoch,
        "tasks",
        tasks.values().stream()
            .map(
                t -> {
                  var row = t.row(now);
                  row.set("progress", t.progress());
                  return row;
                })
            .toList(),
        "draft",
        active == null ? "" : active.draft.toString(),
        "actions",
        ledger.actions(),
        "seq",
        trace.size());
  }

  synchronized void export(Path dir) throws java.io.IOException {
    Json.write(dir.resolve("state.json"), state());
    try (var writer = Files.newBufferedWriter(dir.resolve("trace.jsonl"))) {
      for (var entry : trace) {
        writer.write(str(entry));
        writer.newLine();
      }
    }
  }

  private void ensureOpen() {
    if (closed) throw new IllegalStateException("运行已关闭");
  }

  public synchronized void close() {
    if (closed) return;
    closed = true;
    if (serial != null) serial.cancel();
    if (active != null && active.call != null) active.call.cancel();
    pending.values().forEach(ModelDriver.Call::cancel);
    models.close();
    ledger.close();
  }
}
