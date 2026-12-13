package dev.attention;

import static dev.attention.AlphaForegroundStore.Action;
import static dev.attention.AlphaForegroundStore.ScoreRepair;
import static dev.attention.AlphaForegroundStore.Task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/** 会话线程上的全局单槽调度器，持久提交步骤并驱动受众绑定的渠道交付。 */
final class AlphaForeground implements AutoCloseable {
  private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);
  private static final long COOLDOWN = Duration.ofSeconds(30).toNanos();
  private static final Comparator<Task> ARRIVAL = Comparator.comparing(Task::received).thenComparing(Task::id);
  private static final Set<String> SEND_ADDRESS = Set.of("op", "account_id", "chat_type", "chat_id");
  private static final Set<String> SEND_RESULT = Set.of("op", "account_id", "chat_type", "chat_id",
      "action_key", "outcome", "message_id", "channel_code");

  /** 一项冻结评分及其预测参数。 */
  private record Score(int importance, int urgency, double importanceRate, double urgencyRate,
      Instant measured, Instant expires) {
    /** 使用业务时间计算衰减后的综合评分。 */
    double priority(Instant now) {
      double minutes = Duration.between(measured, now).toMillis() / 60000.0;
      return (bounded(importance + importanceRate * minutes)
          + bounded(urgency + urgencyRate * minutes)) / 2;
    }

    /** 将两轴预测限制在契约分值区间。 */
    private static double bounded(double score) { return Math.max(0, Math.min(100, score)); }
  }

  /** 一次评分的有效现场，标识不依赖轮询时刻和无关会话水位。 */
  private record ScoreView(String id, int protocol, List<Task> candidates, ObjectNode prefix,
      List<ObjectNode> rows, AlphaEvidence.Snapshot snapshot) {}

  /** 单槽调用及其专有的评分分支或待执行任务。 */
  private record Run(Future<?> future, Task execution, ScoreView score,
      ScoreRepair repair, Set<AlphaEvidence.Ref> evidence, Set<AlphaEvidence.Ref> dependencies, AlphaQuestionMemory question) {}

  /** 可返回给评分分支的契约错误。 */
  private static final class ScoreFormat extends IllegalArgumentException {
    final String field;

    /** 记录出错位置及相应的格式约束。 */
    ScoreFormat(String field, String requirement) {
      super(requirement);
      this.field = field;
    }
  }

  final AlphaForegroundStore store;
  private final AlphaLedger ledger;
  private final AlphaConfig config;
  private final AlphaEvidence evidence;
  private final AlphaModel model;
  private final AlphaMemory memory;
  private final String retrievalMode;
  private AlphaQuestionState questionState;
  private final String stream;
  private final Map<String, Long> sendDeadlines = new LinkedHashMap<>();
  private final Map<String, Score> scores = new HashMap<>();
  private final Map<String, ObjectNode> prefixes = new HashMap<>();
  private final Set<String> forced = new LinkedHashSet<>();
  private List<String> scoredPool = List.of();
  private Run running;
  private final AlphaToolQueue queue;
  private String focus;
  private long cooldownUntil;
  private long nextCooldownSave;
  private long knownSeq;
  private long nextAttempt;
  private java.util.function.BooleanSupplier backgroundBusy = () -> false;

  /** 从已验证的账本绑定恢复调度和发送状态。 */
  AlphaForeground(AlphaConfig config, AlphaLedger ledger, AlphaMemory memory,
      AlphaLedger.Binding binding, AlphaModel model, String retrievalMode) throws SQLException {
    this.config = config;
    this.ledger = ledger;
    this.store = new AlphaForegroundStore(ledger);
    this.evidence = new AlphaEvidence(memory, binding.stream());
    this.model = model;
    this.memory = memory;
    this.retrievalMode = retrievalMode;
    this.questionState = store::questionInput;
    this.stream = binding.stream();
    this.knownSeq = binding.head();
    this.focus = store.focus();
    queue = config.tools() ? new AlphaToolQueue(ledger,store,model,stream,config,memory,()->knownSeq) : null;
    this.forced.addAll(store.urgent());
    long remaining = store.cooldown();
    if (remaining > 0) cooldownUntil = System.nanoTime() + Math.min(remaining, COOLDOWN);
    var now = Instant.now();
    long monotonic = System.nanoTime();
    for (var deadline : store.pendingSendDeadlines(SEND_TIMEOUT).entrySet()) {
      var left = Duration.between(now, deadline.getValue());
      long offset = left.isNegative() ? -1 : left.compareTo(SEND_TIMEOUT) > 0
          ? SEND_TIMEOUT.toNanos() : left.toNanos();
      sendDeadlines.put(deadline.getKey(), monotonic + offset);
    }
    expireSends(monotonic);
  }

  /** 与入站回执同事务登记新协议任务和归纳资格。 */
  void durable(String key) throws SQLException {
    if (queue!=null && key.startsWith("msg:")) queue.register(store.task(key));
  }

  /** 接入 Dreaming 已发布代及受众增量登记。 */
  void questionState(AlphaQuestionState state) { this.questionState = state; }

  /** 本地落账后即检查可信的加急指令，无需等待其 Memory 回执。 */
  void preempt() throws SQLException {
    Instant now = Instant.now();
    for (var source : store.openTasks().stream().filter(this::allowed).sorted(ARRIVAL).toList()) {
      if (source.criticalConsumed() || !source.attention().path("isCritical").asBoolean()
          || !source.eligible(now)) continue;
      var targets = source.type().equals("nudge") ? related(source) : List.of(source.id());
      var eligibleTargets = new ArrayList<String>();
      for (String id : targets) {
        var task = store.task(id);
        if (task == null || !task.open() || !task.eligible(now)) continue;
        eligibleTargets.add(id);
        if (queue != null) { queue.interruptUnless(id); continue; }
        if (focus == null && running != null) stopRun();
        if (focus != null && !id.equals(focus)) {
          // 加急可撤销客户端调用，已交付的旧模型片段没有提交入口。
          stopRun();
          pauseFocus();
          startCooldown();
        }
      }
      store.consumeCritical(source.id(), eligibleTargets);
      forced.addAll(eligibleTargets);
    }
  }

  /** 失效命令已受理时废弃尚未提交的模型现场，防止迟到结果沿用旧权限。 */
  void invalidate() throws SQLException {
    if (queue!=null) queue.interruptUnless(null);
    stopRun();
    scores.clear();
    prefixes.clear();
  }

  /** 已确认的本地变更为后续读取设置最低可接受的水位。 */
  void noteChange(long seq) { knownSeq = Math.max(knownSeq, seq); }

  /** 后台槽真实归还后同步推进被抢占的前台任务，直到动作提交或无可执行步骤。 */
  private void drain() throws SQLException, InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
    boolean grace = false;
    while (System.nanoTime() < deadline) {
      if (backgroundBusy.getAsBoolean()) return;
      if (!grace) {
        // 服务端在写出响应后才递减在途计数，短暂让出避免误报双并发。
        Thread.sleep(30);
        grace = true;
      }
      tick();
      if (running != null) {
        if (!running.future().isDone()) Thread.sleep(2);
        continue;
      }
      Instant now = Instant.now();
      boolean pending = store.openTasks().stream().filter(this::allowed)
          .anyMatch(candidate -> candidate.ingest().equals("DURABLE") && candidate.eligible(now));
      if (!pending) return;
      Thread.sleep(2);
    }
  }

  /** 由会话线程注入后台单槽占用判定，前台绝不在后台模型调用在途时抢占。 */
  void backgroundGate(java.util.function.BooleanSupplier busy) { backgroundBusy = busy; }

  /** 判断前台是否没有任何可立即执行、正在推理或等待推理槽的工作。 */
  boolean idle() throws SQLException {
    if (queue!=null && queue.busy()) return false;
    if (running != null) return false;
    Instant now = Instant.now();
    return store.openTasks().stream().filter(this::allowed)
        .noneMatch(task -> task.ingest().equals("PENDING")
            || (task.ingest().equals("DURABLE") && task.eligible(now)));
  }

  /** 推进步骤、到期和下一次模型调用，模型在独立线程等待网络。 */
  void tick() throws SQLException, InterruptedException {
    Instant now = Instant.now();
    if (queue==null) maintainCooldown();
    preempt();
    var open = store.openTasks().stream().filter(this::allowed).toList();
    for (Task task : open) {
      if (task.expired(now)) {
        if (running != null && running.execution() != null && running.execution().id().equals(task.id()))
          stopRun();
        if (queue!=null) queue.expire(task);
        else store.state(task.id(), "EXPIRED");
        clearUrgency(task.id());
        if (task.id().equals(focus)) setFocus(null);
      } else if (task.ingest().equals("DURABLE") && task.type().equals("nudge") && task.eligible(now)) {
        if (queue!=null) queue.attach(task,related(task));
        else store.attach(task, related(task), true);
      }
    }
    var candidates = store.openTasks().stream().filter(this::allowed)
        .filter(task -> task.ingest().equals("DURABLE") && task.eligible(now) && !task.type().equals("nudge"))
        .sorted(ARRIVAL).toList();
    if (queue!=null) {
      if (!backgroundBusy.getAsBoolean() && !store.pendingInvalidation()) {
        for (String id : List.copyOf(forced)) if (!store.task(id).open()) clearUrgency(id);
        queue.tick(candidates,forced,this::related);
      }
      return;
    }
    var pool = candidates.stream().map(Task::id).toList();
    if (!pool.equals(scoredPool)) {
      scores.clear();
      prefixes.clear();
      scoredPool = pool;
    }
    if (running != null) {
      if (!running.future().isDone()) return;
      finish(candidates, now);
      return;
    }
    // 后台模型调用在途时前台等待单槽，避免两个真实云端请求并发。
    if (backgroundBusy.getAsBoolean()) return;
    for (String id : List.copyOf(forced)) {
      Task task = store.task(id);
      if (!task.open() || (!task.ingest().equals("PENDING") && !task.ingest().equals("DURABLE")))
        clearUrgency(id);
    }
    if (candidates.isEmpty() || (nextAttempt != 0 && System.nanoTime() - nextAttempt < 0)
        || store.pendingInvalidation()) return;

    Task current = candidates.stream().filter(task -> task.id().equals(focus)).findFirst().orElse(null);
    if (current == null && focus != null) setFocus(null);
    var urgent = candidates.stream().filter(task -> forced.contains(task.id())).findFirst().orElse(null);
    if (urgent != null) {
      if (current != null && !urgent.id().equals(current.id())) {
        pauseFocus();
        startCooldown();
      }
      if (needsClassification(urgent, config.scoreProtocolVersion()) && !hasScore(urgent, now))
        score(candidates.stream().filter(task -> task.audience().equals(urgent.audience())).toList(), current, now);
      else execute(urgent, now);
      return;
    }
    // 等待已从本地受理的加急先完成入账，避免在空档恢复刚暂停的普通任务。
    if (!forced.isEmpty() && open.stream().anyMatch(task -> forced.contains(task.id())
        && task.ingest().equals("PENDING"))) return;
    var due = new LinkedHashMap<String, List<Task>>();
    for (var task : candidates) due.computeIfAbsent(task.audience(), ignored -> new ArrayList<>()).add(task);
    for (var group : due.values()) {
      if (group.stream().anyMatch(task -> !scores.containsKey(task.id())
          || !now.isBefore(scores.get(task.id()).expires()))) {
        if (score(group, current, now)) return;
      }
    }
    Task best = candidates.stream().filter(task -> hasScore(task, now))
        .max(Comparator.comparingDouble((Task t) -> priority(t, now))
            .thenComparing(ARRIVAL.reversed())).orElse(null);
    if (best == null) return;
    if (current == null || !hasScore(current, now)) {
      if (current != null) pauseFocus();
      execute(best, now);
    } else {
      double focused = priority(current, now);
      double lead = priority(best, now) - focused;
      if (!best.id().equals(current.id()) && lead > 0
          && lead >= 10 * Math.min(1, (100 - focused) / 30)
          && (cooldownUntil == 0 || System.nanoTime() - cooldownUntil >= 0)) {
        pauseFocus();
        startCooldown();
        execute(best, now);
      } else {
        execute(current, now);
      }
    }
  }

  /** 非结构化消息先取得持久归类，结构化任务仍按其受信类型调度。 */
  private static boolean needsClassification(Task task, int protocol) {
    return protocol == 3 && task.type().equals("message") && task.classification() == null;
  }

  /** 检查当前任务是否仍有可用于调度的评分。 */
  private boolean hasScore(Task task, Instant now) {
    var score = scores.get(task.id());
    return score != null && now.isBefore(score.expires());
  }

  /** 读取来源并组装同一受众当前可见的评分现场。 */
  private ScoreView scoreView(List<Task> candidates, Task current, Instant now, int protocol)
      throws SQLException, InterruptedException {
    Task first = candidates.getFirst();
    Task contextFocus = current != null && current.audience().equals(first.audience()) ? current : null;
    var refs = new LinkedHashSet<AlphaEvidence.Ref>();
    for (Task task : candidates) refs.addAll(references(task));
    var snapshot = read(context(first), refs, now);
    if (snapshot == null) return null;
    var prefix = prefix(first.audience(), contextFocus, snapshot);
    var rows = new ArrayList<ObjectNode>();
    for (Task task : candidates) {
      var row = subject(task, snapshot);
      row.set("evidence", Json.M.valueToTree(snapshot.modelItems(references(task))));
      row.set("relatedIds", Json.M.valueToTree(related(task)));
      rows.add(row);
    }
    var identity = Json.obj("prefix", prefix, "candidates", rows, "evidence",
        snapshot.modelItems(new LinkedHashSet<>(snapshot.items().keySet().stream()
            .sorted(Comparator.comparing(AlphaEvidence.Ref::id).thenComparingLong(AlphaEvidence.Ref::revision))
            .toList())));
    String id = "score:" + Json.hash(Json.str(identity).getBytes(StandardCharsets.UTF_8));
    return new ScoreView(scoreId(id, protocol), protocol, candidates, prefix, rows, snapshot);
  }

  /** 稳定标识保留阶段二已有账本键，同时区分新版本的修复分支。 */
  private static String scoreId(String id, int protocol) {
    return protocol == 2 ? id : id + "/v3";
  }

  /** 开启或恢复可用的评分分支，作废批次让出调度机会。 */
  private boolean score(List<Task> candidates, Task current, Instant now)
      throws SQLException, InterruptedException {
    var view = scoreView(candidates, current, now, config.scoreProtocolVersion());
    if (view == null) {
      for (var task : candidates) {
        if (config.scoreProtocolVersion() == 3 && task.type().equals("message") && store.route(task.id()) == null)
          store.saveRoute(task.id(), AlphaQuestion.retryable());
      }
      delay();
      return true;
    }
    String base = view.protocol() == 2 ? view.id() : view.id().substring(0, view.id().length() - 3);
    int otherProtocol = view.protocol() == 2 ? 3 : 2;
    String otherId = scoreId(base, otherProtocol);
    var repair = store.scoreRepair(otherId);
    if (repair != null && !repair.exhausted()) {
      view = new ScoreView(otherId, otherProtocol, view.candidates(), view.prefix(), view.rows(), view.snapshot());
    } else {
      repair = store.scoreRepair(view.id());
      if (repair != null && repair.exhausted()) return false;
      if (repair == null) {
        repair = new ScoreRepair(now, 0, List.of(), false);
        store.saveScoreRepair(view.id(), repair);
      }
    }
    for (Task task : candidates) {
      var visible = new LinkedHashSet<>(references(task));
      if (current != null && current.audience().equals(task.audience())) visible.addAll(references(current));
      recordEvidence(task, "score_batch", view.snapshot(), visible, now);
    }
    submitScore(view, repair);
    return true;
  }

  /** 使用首轮冻结的操作参数和此前的修复对话占用单推理槽。 */
  private void submitScore(ScoreView view, ScoreRepair repair) {
    var input = Json.obj("asOf", repair.dispatched(), "focusId", view.prefix().path("focusId"),
        "candidates", view.rows());
    running = new Run(model.submit("score_batch", input,
        model.scoreMessages(view.prefix(), input, view.protocol()), repair.feedback()),
        null, view, repair, Set.of(), Set.of(), null);
  }

  /** 发起当前焦点下一步执行，保存此次模型看到的完整依赖集合。 */
  private void execute(Task task, Instant now) throws SQLException, InterruptedException {
    if (task.type().equals("message") && ("QUESTION".equals(task.classification()) || "MIXED".equals(task.classification()))) {
      executeQuestion(task);
      return;
    }
    var refs = references(task);
    var snapshot = read(context(task), refs, now);
    if (snapshot == null) { delay(); return; }
    if (task.type().equals("checklist") && !snapshot.items().containsKey(own(task))) {
      store.state(task.id(), "FAILED");
      clearUrgency(task.id());
      setFocus(null);
      return;
    }
    ObjectNode cached = prefixes.remove(task.audience());
    Task contextFocus = task.id().equals(focus) || task.count() > 0 ? task : null;
    ObjectNode prefix = prefix(task.audience(), contextFocus, snapshot);
    // 评分与执行共用同一现场。权限改变或焦点切换后只使用重新核验的新前缀。
    if (prefix.equals(cached)) prefix = cached;
    var input = Json.obj("target", subject(task, snapshot), "evidence", snapshot.modelItems(refs));
    var available = new LinkedHashSet<>(refs);
    available.retainAll(snapshot.items().keySet());
    var dependencies = new LinkedHashSet<>(snapshot.items().keySet());
    recordEvidence(task, "execute", snapshot, refs, now);
    store.state(task.id(), "RUNNING");
    setFocus(task.id());
    running = new Run(model.submit("execute", prefix, input), task, null, null,
        available, dependencies, null);
  }

  /** 普通问答使用固定入站边界，其他前台任务仍走既有执行协议。 */
  private void executeQuestion(Task task) throws SQLException {
    var input = questionState.freeze(task);
    if (input == null || "MIXED".equals(task.classification()) && !input.allowed().containsKey(own(task))) {
      if (store.route(task.id()) == null) store.saveRoute(task.id(), AlphaQuestion.retryable());
      delay();
      return;
    }
    var asOf = Instant.parse(task.request().path("occurred_at").asText());
    var context = context(task);
    var prior = store.route(task.id());
    var read = new AlphaQuestionMemory(memory, stream, context, asOf, knownSeq, config.recallProfile(), prior);
    var target = Json.obj("eventId", task.id(), "type", task.type(),
        "committedCount", task.count(), "text", task.request().path("content"));
    var question = new AlphaQuestion(read, model, target,
        Json.obj("conversation_id", task.audience()), input, store.reserveDeltas(task.id(), input.pending()),
        config.maxScoreAttempts(), retrievalMode, prior);
    store.state(task.id(), "RUNNING");
    setFocus(task.id());
    running = new Run(model.submit(question::run), task, null, null, Set.of(), Set.of(), read);
  }

  /** 只接受仍有资格的单槽结果，验证后再应用整个评分批或提交一步。 */
  private void finish(List<Task> candidates, Instant now) throws SQLException, InterruptedException {
    Run call = running;
    running = null;
    try {
      Object raw = call.future().get();
      if (call.score() != null) {
        finishScore(call, (String) raw, candidates, now);
      } else if (call.execution().eligible(now) && call.execution().id().equals(focus)) {
        if (call.question() != null) {
          finishQuestion(call, (AlphaQuestion.Result) raw, now);
          return;
        }
        JsonNode value = Json.parse((String) raw);
        if (value == null || !value.isObject()) throw new IllegalArgumentException("model result");
        var verified = read(context(call.execution()), call.dependencies(), now);
        if (verified != null && verified.items().keySet().containsAll(call.dependencies())) {
          commit(call, value, verified, now, null);
        } else {
          store.state(call.execution().id(), "PAUSED");
          delay();
        }
      }
    } catch (ExecutionException | IllegalArgumentException e) {
      if (call.execution() != null) {
        store.state(call.execution().id(), "FAILED");
        clearUrgency(call.execution().id());
        setFocus(null);
      }
      delay();
    }
  }

  /** 在唯一出站提交边界重核模型看过的所有已登记依赖。 */
  private void finishQuestion(Run call, AlphaQuestion.Result result, Instant now)
      throws InterruptedException, SQLException {
    var task = call.execution();
    var dependencies = new LinkedHashSet<>(result.dependencies());
    dependencies.add(own(task));
    var route = result.route().put("score_protocol_version", config.scoreProtocolVersion());
    var asOf = Instant.parse(task.request().path("occurred_at").asText());
    var verified = result.answer() == null ? null : evidence.read(context(task), dependencies, asOf, knownSeq,
        1, () -> route.put("source_read_calls", route.path("source_read_calls").asInt() + 1));
    if (verified != null) knownSeq = Math.max(knownSeq, verified.through());
    if (verified == null || !verified.items().keySet().containsAll(dependencies)) {
      store.saveRoute(task.id(), route.put("answer_status", "RETRYABLE"));
      store.state(task.id(), "PAUSED");
      delay();
      return;
    }
    commit(new Run(call.future(), task, null, null, result.evidence(), dependencies, call.question()),
        result.answer(), verified, now, route);
  }

  /** 复核评分现场，仅向仍有效的原分支回送格式错误。 */
  private void finishScore(Run call, String raw, List<Task> candidates, Instant now)
      throws SQLException, InterruptedException {
    var original = call.score();
    String audience = original.candidates().getFirst().audience();
    var group = candidates.stream().filter(task -> task.audience().equals(audience)).toList();
    if (group.isEmpty() || !group.stream().map(Task::id).toList()
        .equals(original.candidates().stream().map(Task::id).toList())) return;
    Task current = group.stream().filter(task -> task.id().equals(focus)).findFirst().orElse(null);
    var latest = scoreView(group, current, now, original.protocol());
    if (latest == null || !original.id().equals(latest.id())) return;
    try {
      applyScores(call, scoreJson(raw), now);
    } catch (ScoreFormat invalid) {
      var prior = call.repair();
      int attempts = prior.attempts() + 1;
      if (attempts >= config.maxScoreAttempts()) {
        store.saveScoreRepair(original.id(), new ScoreRepair(prior.dispatched(), attempts, List.of(), true));
        System.err.println(Json.str(Json.obj("level", "FATAL", "code", "SCORE_FORMAT_EXHAUSTED",
            "score_id", original.id(), "attempts", attempts, "field", invalid.field)));
        return;
      }
      var feedback = new ArrayList<>(prior.feedback());
      if (raw != null) feedback.add(Json.obj("role", "assistant", "content", raw));
      feedback.add(Json.obj("role", "user", "content",
          invalid.field + "：" + invalid.getMessage() + "。请重新返回完整的 scores JSON 对象。"));
      var repaired = new ScoreRepair(prior.dispatched(), attempts, List.copyOf(feedback), false);
      store.saveScoreRepair(original.id(), repaired);
      // 使用最初已冻结的现场，最新回读仅决定它是否仍可继续。
      submitScore(original, repaired);
    }
  }

  /** 完整解析评分正文，拒绝缺失字段、尾随文本与重复 JSON 键。 */
  private static JsonNode scoreJson(String raw) {
    if (raw == null)
      throw new ScoreFormat("choices[0].message.content", "必须提供包含评分对象的字符串");
    try {
      var value = Json.M.reader().with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
          .readTree(raw);
      if (value != null && value.isObject()) return value;
    } catch (java.io.IOException e) {
      throw new ScoreFormat("json", "必须是完整 JSON 对象，不得包含围栏、尾随正文或重复字段");
    }
    throw new ScoreFormat("json", "必须是完整 JSON 对象");
  }

  /** 验证整个评分批的成员、分值和有效期，再一次性更新本地缓存。 */
  private void applyScores(Run call, JsonNode result, Instant now) throws SQLException {
    var byId = new HashMap<String, Task>();
    call.score().candidates().forEach(task -> byId.put(task.id(), task));
    var batch = new HashMap<String, Score>();
    var times = new HashMap<String, ObjectNode>();
    var classifications = new HashMap<String, AlphaClassification>();
    var rows = result.path("scores");
    if (!rows.isArray() || rows.size() != byId.size())
      throw new ScoreFormat("scores", "每个候选恰好需要一项评分");
    for (int index = 0; index < rows.size(); index++) {
      var row = rows.get(index);
      String field = "scores[" + index + "].";
      String id = row.path("eventId").textValue();
      var importance = row.path("baseImportance");
      var urgency = row.path("baseUrgency");
      var ir = row.path("importanceRatePerMin");
      var ur = row.path("urgencyRatePerMin");
      var life = row.path("validMinutes");
      if (!byId.containsKey(id) || batch.containsKey(id))
        throw new ScoreFormat(field + "eventId", "必须是未重复的候选标识");
      if (!axis(importance)) throw new ScoreFormat(field + "baseImportance", "必须是 0–100 的整数");
      if (!axis(urgency)) throw new ScoreFormat(field + "baseUrgency", "必须是 0–100 的整数");
      if (!ir.isNumber() || !Double.isFinite(ir.doubleValue()))
        throw new ScoreFormat(field + "importanceRatePerMin", "必须是有限数值");
      if (!ur.isNumber() || !Double.isFinite(ur.doubleValue()))
        throw new ScoreFormat(field + "urgencyRatePerMin", "必须是有限数值");
      if (!life.isIntegralNumber() || !life.canConvertToInt() || life.intValue() <= 0)
        throw new ScoreFormat(field + "validMinutes", "必须是正整数");
      Instant dispatched = call.repair().dispatched();
      Instant expiry = dispatched.plusSeconds(life.intValue() * 60L);
      batch.put(id, new Score(importance.intValue(), urgency.intValue(), ir.doubleValue(),
          ur.doubleValue(), dispatched, expiry));
      var nudges = row.path("nudgeTargets");
      if (!nudges.isMissingNode() && (!nudges.isArray()
          || java.util.stream.StreamSupport.stream(nudges.spliterator(), false).anyMatch(nudge -> !nudge.isTextual())))
        throw new ScoreFormat(field + "nudgeTargets", "必须是任务标识字符串的数组");
      if (row.has("contextOnly") && !row.path("contextOnly").isBoolean())
        throw new ScoreFormat(field + "contextOnly", "必须是布尔值");
      var task = byId.get(id);
      if (needsClassification(task, call.score().protocol())) {
        try {
          classifications.put(id, AlphaClassification.parse(row, task.request().path("content").asText()));
        } catch (IllegalArgumentException invalid) {
          throw new ScoreFormat(field + "classification/fact_spans", "必须给出合法分类和原文码点区间");
        }
      }
      try {
        times.put(id, AlphaAttention.modelTimes(row, task.received(), task.attention()));
      } catch (IllegalArgumentException invalid) {
        throw new ScoreFormat(field + invalid.getMessage(), "需要符合时间和相对时间字段约定");
      }
    }
    // 格式正确但已过期的评分不再沿用原时间和修复对话，下一轮从新现场开始。
    if (batch.values().stream().anyMatch(score -> !score.expires().isAfter(now))) {
      store.clearScoreRepair(call.score().id());
      return;
    }
    ledger.transaction(() -> {
      store.clearScoreRepair(call.score().id());
      for (var row : rows) {
        var task = byId.get(row.path("eventId").asText());
        store.modelTimes(task.id(), times.get(task.id()));
        var classification = classifications.get(task.id());
        if (classification != null) store.classify(task.id(), classification);
        if (classification != null && classification.kind() == AlphaClassification.Kind.FACT
            && task.type().equals("message")) {
          store.state(task.id(), "DONE");
          store.clearUrgency(task.id());
        } else if (task.state().equals("PENDING")) store.state(task.id(), "READY");
        if (task.type().equals("message")) attachScoredNudges(task, row);
      }
    });
    classifications.forEach((id, value) -> {
      if (value.kind() == AlphaClassification.Kind.FACT && byId.get(id).type().equals("message"))
        forced.remove(id);
    });
    scores.putAll(batch);
    prefixes.put(call.score().candidates().getFirst().audience(), call.score().prefix());
  }

  /** 只接受模型对本会话显式关联的催办判断。 */
  private void attachScoredNudges(Task task, JsonNode row) throws SQLException {
    var links = related(task);
    var nudges = new ArrayList<String>();
    for (var id : row.path("nudgeTargets")) {
      if (id.isTextual() && links.contains(id.textValue())) nudges.add(id.textValue());
    }
    if (!nudges.isEmpty()) store.attachWithinTransaction(task, nudges, row.path("contextOnly").asBoolean(false));
  }

  /** 检查模型只提交当前合法步骤且引文属于本轮合格证据。 */
  private void commit(Run call, JsonNode value, AlphaEvidence.Snapshot verified, Instant now, JsonNode route)
      throws SQLException {
    Task task = call.execution();
    boolean list = task.type().equals("checklist");
    String kind = list ? "append" : "notify";
    int index = list ? task.count() : 0;
    String content = text(value, "value");
    if (!task.id().equals(text(value, "eventId")) || !kind.equals(text(value, "kind"))
        || !value.path("index").isIntegralNumber() || !value.path("index").canConvertToInt()
        || index != value.path("index").intValue() || !value.hasNonNull("checkpoint")
        || (list && !task.attention().path("items").get(index).asText().equals(content)))
      throw new IllegalArgumentException("execute");
    var refs = new LinkedHashSet<AlphaEvidence.Ref>();
    if (value.has("source_refs") && !value.path("source_refs").isArray())
      throw new IllegalArgumentException("source_refs");
    for (var raw : value.path("source_refs")) {
      var ref = AlphaEvidence.Ref.read(AlphaControl.reference(raw, "source_refs"));
      if (!call.evidence().contains(ref)) throw new IllegalArgumentException("source_refs");
      refs.add(ref);
    }
    boolean done = !list || index + 1 == task.attention().path("items").size();
    String key = task.id() + (list ? "/item:" + index : "/message");
    store.commit(task, new Action(key, task.id(), kind, index, content, AlphaEvidence.json(refs),
        AlphaEvidence.json(call.dependencies()), "QUEUED", null), value.path("checkpoint"), done,
        stream, verified.readSeq(), now, route);
    if (done) {
      setFocus(null);
      clearUrgency(task.id());
    }
  }

  /** 整理受众可见的已提交现场，失效依赖使整块检查点不进入模型。 */
  private ObjectNode prefix(String audience, Task current, AlphaEvidence.Snapshot snapshot) throws SQLException {
    if (current == null) return Json.obj("conversation_id", audience, "focusId", null, "committed", List.of());
    var committed = new ArrayList<ObjectNode>();
    boolean checkpointEligible = true;
    for (var action : store.actions(current.id())) {
      if (snapshot.items().keySet().containsAll(refs(action.dependencies())))
        committed.add(Json.obj("kind", action.kind(), "index", action.index(), "value", action.content()));
      else checkpointEligible = false;
    }
    return Json.obj("conversation_id", audience, "focusId", current.id(), "committed", committed,
        "checkpoint", checkpointEligible ? current.checkpoint() : null);
  }

  /** 仅在事件原文通过 CITE 核验后才把正文和清单项交给模型。 */
  private ObjectNode subject(Task task, AlphaEvidence.Snapshot snapshot) {
    var own = snapshot.items().get(own(task));
    var times = Json.obj("notBefore", task.time("notBefore"), "deadline", task.time("deadline"),
        "expires", task.time("expires"), "blocksAt", task.time("blocksAt"));
    var value = Json.obj("eventId", task.id(), "type", task.type(), "committedCount", task.count(),
        "receivedAt", task.received(), "times", times);
    if (own != null) {
      // 归类与评分需要完整原文；回读窗口可能只覆盖前 16,384 码点。
      String full = task.request().path("content").asText(null);
      value.set("text", full != null ? Json.M.valueToTree(full) : own.path("text"));
      if (task.type().equals("checklist")) value.set("items", task.attention().path("items"));
    }
    return value;
  }

  /** 登记模型现场中每批证据及递归上游的实际读取水位。 */
  private void recordEvidence(Task task, String phase, AlphaEvidence.Snapshot snapshot,
      Set<AlphaEvidence.Ref> exposed, Instant now) throws SQLException {
    var applicable = new LinkedHashSet<>(exposed);
    var pending = new ArrayList<>(applicable);
    for (int index = 0; index < pending.size(); index++) {
      JsonNode item = snapshot.items().get(pending.get(index));
      if (item == null) continue;
      for (var ref : AlphaEvidence.dependencies(item)) if (applicable.add(ref)) pending.add(ref);
    }
    store.recordEvidence(task, phase, stream, snapshot, applicable, now);
  }

  /** 汇总当前原文、显式引用、关联事实及历史检查点依赖。 */
  private LinkedHashSet<AlphaEvidence.Ref> references(Task task) throws SQLException {
    var refs = refs(task.attention().path("source_refs"));
    refs.add(own(task));
    for (String id : related(task)) {
      var previous = store.task(id);
      if (previous != null && previous.ingest().equals("DURABLE")) refs.add(own(previous));
    }
    for (Task update : store.relatedCandidates(task)) {
      if (related(update).contains(task.id())) refs.add(own(update));
    }
    for (var action : store.actions(task.id())) refs.addAll(refs(action.dependencies()));
    return refs;
  }

  /** Read explicit relations and the original in-conversation reply link. */
  private List<String> related(Task task) {
    var ids = new LinkedHashSet<String>();
    for (var id : task.attention().path("relatedIds")) ids.add(id.asText());
    if (task.replyId() != null)
      ids.add("msg:" + Json.hash((task.audience() + "\n" + task.replyId()).getBytes(
          java.nio.charset.StandardCharsets.UTF_8)));
    ids.remove(task.id());
    return List.copyOf(ids);
  }

  /** 复用账本中已核验的会话上下文进行受众读取。 */
  private ObjectNode context(Task task) {
    return ((ObjectNode) task.request().path("context")).deepCopy();
  }

  /** Advance the observed watermark only after verifying the fixed changes window. */
  private AlphaEvidence.Snapshot read(ObjectNode context, Set<AlphaEvidence.Ref> refs, Instant now)
      throws InterruptedException {
    var snapshot = evidence.read(context, refs, now, knownSeq);
    if (snapshot != null) knownSeq = Math.max(knownSeq, snapshot.through());
    return snapshot;
  }

  /** Return the durable original observation reference. */
  private static AlphaEvidence.Ref own(Task task) { return AlphaEvidence.Ref.read(task.receipt()); }

  /** Restore references from normalized persisted JSON. */
  private static LinkedHashSet<AlphaEvidence.Ref> refs(JsonNode node) {
    var result = new LinkedHashSet<AlphaEvidence.Ref>();
    node.forEach(ref -> result.add(AlphaEvidence.Ref.read(ref)));
    return result;
  }

  /** Return read-only public progress without draft text or other audiences. */
  JsonNode progress(JsonNode frame) throws SQLException, InterruptedException {
    AlphaEvent.validateFields(frame, Set.of("op", "event_id"));
    String key = AlphaEvent.matching(frame, "event_id", AlphaAttention.MESSAGE_ID);
    var task = store.task(key);
    if (task == null || !allowed(task)) return AlphaSession.result("progress", key, "NOT_FOUND");
    if (task.ingest().equals("REFUSED") || task.ingest().equals("CONFLICT"))
      return ledger.find(key).result("progress");
    if (!task.ingest().equals("DURABLE")) return AlphaSession.result("progress", key, "WAITING_INGEST");
    // 后台真实调用在途时，查询等待短暂让出边界；只有前台真正提交动作后才报告 DONE。
    boolean blocked = backgroundBusy.getAsBoolean() && task.open();
    if (blocked) {
      long until = System.nanoTime() + Duration.ofMillis(500).toNanos();
      while (backgroundBusy.getAsBoolean() && System.nanoTime() < until) Thread.sleep(5);
      if (!backgroundBusy.getAsBoolean()) drain();
      task = store.task(key);
      if (task == null) return AlphaSession.result("progress", key, "NOT_FOUND");
    }
    var result = AlphaSession.result("progress", key, task.state()).put("committed_count", task.count())
        .put("nudge_count", store.nudgeCount(key, Instant.now()));
    var route = store.route(task.id());
    if (route!=null && route.has("protocol")) result.set("interaction",AlphaToolQueue.publicView(route));
    else if (route != null) result.set("memory_route", visibleRoute(task, (ObjectNode) route));
    var actions = result.putArray("actions");
    for (var action : store.actions(key)) {
      var row = Json.obj("action_key", action.key(), "kind", action.kind(), "index", action.index(),
          "delivery", action.delivery());
      if (action.delivery().equals("SENT")) row.put("message_id", action.receipt());
      if (action.delivery().equals("FAILED")) row.put("channel_code", action.receipt());
      actions.add(row);
    }
    return result;
  }

  /** 诊断中的模型查询留在本地账本；读端只返回仍可引用的证据标识。 */
  private ObjectNode visibleRoute(Task task, ObjectNode route) throws InterruptedException {
    route.remove(List.of("queries", "memory_calls", "delta_bodies"));
    var cited = new LinkedHashSet<AlphaEvidence.Ref>();
    for (var part : route.path("parts")) cited.addAll(refs(part.path("refs")));
    if (cited.isEmpty()) return route;
    var time = Instant.parse(task.request().path("occurred_at").asText());
    var snapshot = evidence.read(context(task), cited, time, knownSeq, 1, () -> {});
    Set<AlphaEvidence.Ref> visible = snapshot == null ? Set.of() : snapshot.items().keySet();
    for (var part : route.path("parts")) {
      var retained = refs(part.path("refs"));
      retained.retainAll(visible);
      var row = (ObjectNode) part;
      row.set("refs", AlphaEvidence.json(retained));
      if (retained.isEmpty()) row.put("basis", "UNKNOWN");
    }
    return route;
  }

  /** 直接交付已冻结的首项动作，先持久化交付时刻和期限。 */
  JsonNode nextSend(JsonNode frame) throws SQLException {
    if (!admitAddress(frame)) return ignored();
    AlphaEvent.validateFields(frame, SEND_ADDRESS);
    String type = frame.path("chat_type").asText();
    String id = frame.path("chat_id").asText();
    var queued = store.queued(type, id);
    if (queued.isEmpty()) return Json.obj("type", "empty");
    var action = queued.getFirst();
    var task = store.task(action.event());
    var handed = Instant.now();
    long monotonic = System.nanoTime();
    store.attempt(action, handed, handed.plus(SEND_TIMEOUT));
    sendDeadlines.put(action.key(), monotonic + SEND_TIMEOUT.toNanos());
    return Json.obj("type", "send", "action_key", action.key(), "conversation_id", task.audience(),
        "content", action.content(), "source_refs", action.citations());
  }

  /** 仅结算在给定可信时刻之前已经过期的在途动作。 */
  void expireSends(long observedNanos) throws SQLException {
    var due = sendDeadlines.entrySet().stream()
        .filter(entry -> observedNanos - entry.getValue() > 0).map(Map.Entry::getKey).toList();
    for (String key : due) {
      store.timeout(key);
      sendDeadlines.remove(key);
      System.err.println(Json.str(Json.obj("level", "ERROR", "code", "SEND_TIMEOUT", "action_key", key)));
    }
  }

  /** 按受信入口接收时间结算首份有效凭据，迟到与未知结果不改账。 */
  JsonNode sendResult(JsonNode frame) throws SQLException {
    if (!admitAddress(frame)) return ignored();
    AlphaEvent.validateFields(frame, SEND_RESULT);
    String key = AlphaEvent.bounded(frame, "action_key", 256);
    String outcome = AlphaControl.choice(frame, "outcome", Set.of("SUCCESS", "UNKNOWN", "REJECTED"));
    if (!outcome.equals("SUCCESS") && frame.has("message_id")) throw new AlphaEvent.InvalidInput("message_id");
    if (!outcome.equals("REJECTED") && frame.has("channel_code"))
      throw new AlphaEvent.InvalidInput("channel_code");
    String receipt = switch (outcome) {
      case "SUCCESS" -> AlphaEvent.bounded(frame, "message_id", 128);
      case "REJECTED" -> AlphaEvent.bounded(frame, "channel_code", Integer.MAX_VALUE);
      default -> null;
    };
    var previous = store.attempted(frame.path("chat_type").asText(), frame.path("chat_id").asText(), key);
    String state = switch (outcome) {
      case "SUCCESS" -> "SENT";
      case "REJECTED" -> "FAILED";
      default -> "ATTEMPTED";
    };
    if (previous == null) return delivery(key, "NOT_FOUND", null);
    if (Set.of("SENT", "FAILED").contains(previous.delivery())) {
      if (previous.delivery().equals("FAILED") && store.timedOut(key))
        return delivery(key, previous.delivery(), previous.receipt());
      if (receipt != null && (!state.equals(previous.delivery()) || !receipt.equals(previous.receipt())))
        return Json.obj("type", "error", "code", "DELIVERY_CONFLICT", "action_key", key);
      return delivery(key, previous.delivery(), previous.receipt());
    }
    if (receipt != null) {
      store.delivery(previous, state, receipt);
      sendDeadlines.remove(key);
    }
    return delivery(key, state, receipt);
  }

  /** Check the syntactic and allowlist properties of an authenticated adapter address. */
  private boolean admitAddress(JsonNode frame) {
    String account = AlphaEvent.matching(frame, "account_id", AlphaConfig.ACCOUNT);
    if (!account.equals(config.account())) return false;
    String type = AlphaControl.choice(frame, "chat_type", Set.of("group", "private"));
    String id = AlphaEvent.matching(frame, "chat_id",
        type.equals("group") ? AlphaConfig.GROUP : AlphaConfig.ACCOUNT);
    return config.allows(type, id);
  }

  /** Create the adapter result without including outbox content. */
  private static ObjectNode delivery(String key, String state, String receipt) {
    var result = Json.obj("type", "result", "op", "send_result", "action_key", key, "delivery", state);
    if (state.equals("SENT")) result.put("message_id", receipt);
    if (state.equals("FAILED")) result.put("channel_code", receipt);
    return result;
  }

  /** Keep blocked addresses indistinguishable from any other out-of-scope adapter event. */
  private static ObjectNode ignored() { return Json.obj("type", "ignored", "code", "OUT_OF_SCOPE"); }

  /** Verify the task still belongs to the current adapter allowlist. */
  private boolean allowed(Task task) { return config.allows(task.chatType(), task.chatId()); }

  /** Apply the stored score as of the current business time. */
  private double priority(Task task, Instant now) { return scores.get(task.id()).priority(now); }

  /** Require a bounded integer score axis. */
  private static boolean axis(JsonNode value) {
    return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0 && value.intValue() <= 100;
  }

  /** Require nonempty text from the model boundary. */
  private static String text(JsonNode parent, String field) {
    JsonNode value = parent.path(field);
    if (!value.isTextual() || value.textValue().isBlank()) throw new IllegalArgumentException(field);
    return value.textValue();
  }

  /** Defer retry briefly when the evidence service or model is unavailable. */
  private void delay() { nextAttempt = System.nanoTime() + Duration.ofSeconds(1).toNanos(); }

  /** Cancel the active model call and revoke its privilege to commit. */
  private void stopRun() throws SQLException {
    if (running == null) return;
    Run interrupted = running;
    running = null;
    if (interrupted.question() != null) {
      interrupted.question().cancel();
      var route = AlphaQuestion.retryable();
      interrupted.question().counts(route);
      if (route.path("recall_calls").asInt() > 0) route.put("path", "NATIVE_GAP");
      store.saveRoute(interrupted.execution().id(), route);
    }
    interrupted.future().cancel(true);
    if (interrupted.execution() != null) store.state(interrupted.execution().id(), "PAUSED");
  }

  /** Persist the old focus as resumable while removing its active priority claim. */
  private void pauseFocus() throws SQLException {
    if (focus != null) store.state(focus, "PAUSED");
    setFocus(null);
  }

  /** 让重启恢复同一焦点，避免冷却期内重新选定优先级最高的候选。 */
  private void setFocus(String id) throws SQLException {
    store.focus(id);
    focus = id;
  }

  /** 已完成或终止的加急不再占据优先位置。 */
  private void clearUrgency(String id) throws SQLException {
    if (forced.remove(id)) store.clearUrgency(id);
  }

  /** Begin a fresh ordinary-preemption cooldown at the actual switch boundary. */
  private void startCooldown() throws SQLException {
    store.cooldown(COOLDOWN);
    long now = System.nanoTime();
    cooldownUntil = now + COOLDOWN;
    nextCooldownSave = now + Duration.ofSeconds(1).toNanos();
  }

  /** Save a conservative monotonic duration for restart without using wall time. */
  private void maintainCooldown() throws SQLException {
    long now = System.nanoTime();
    if (cooldownUntil == 0 || now - nextCooldownSave < 0) return;
    long remaining = Math.max(0, cooldownUntil - now);
    store.cooldown(remaining);
    if (remaining == 0) cooldownUntil = 0;
    nextCooldownSave = now + Duration.ofSeconds(1).toNanos();
  }

  /** Clean shutdown with the final monotonic cooldown and without retaining a draft task. */
  @Override public void close() throws SQLException {
    if (queue!=null) queue.interruptUnless(null);
    stopRun();
    if (cooldownUntil != 0) store.cooldown(Math.max(0, cooldownUntil - System.nanoTime()));
  }
}
