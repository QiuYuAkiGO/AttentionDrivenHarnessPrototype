package dev.attention;

import static dev.attention.AlphaForegroundStore.Action;
import static dev.attention.AlphaForegroundStore.Task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 会话线程上的全局单槽调度器，持久提交步骤并驱动受众绑定的渠道交付。 */
final class AlphaForeground implements AutoCloseable {
  private static final Duration SEND_TIMEOUT = Duration.ofSeconds(10);
  private static final Comparator<Task> ARRIVAL = Comparator.comparing(Task::received).thenComparing(Task::id);
  private static final Set<String> SEND_ADDRESS = Set.of("op", "account_id", "chat_type", "chat_id");
  private static final Set<String> SEND_RESULT = Set.of("op", "account_id", "chat_type", "chat_id",
      "action_key", "outcome", "message_id", "channel_code");

  final AlphaForegroundStore store;
  private final AlphaLedger ledger;
  private final AlphaConfig config;
  private final AlphaEvidence evidence;
  private final Map<String, Long> sendDeadlines = new LinkedHashMap<>();
  private final Set<String> forced = new LinkedHashSet<>();
  private final AlphaToolQueue queue;
  private long knownSeq;
  private final AlphaModel executor;
  private long cursor, nextPoll;
  private Long through;
  private java.util.concurrent.Future<AlphaEvidence.Page> page;

  /** 从已验证的账本绑定恢复调度和发送状态。 */
  AlphaForeground(AlphaConfig config, AlphaLedger ledger, AlphaMemory memory,
      AlphaLedger.Binding binding, AlphaModel model) throws SQLException {
    this.config = config;
    this.ledger = ledger;
    this.store = new AlphaForegroundStore(ledger);
    this.evidence = new AlphaEvidence(memory, binding.stream());
    this.knownSeq = binding.head();
    this.executor = model;
    cursor = binding.head();
    queue = new AlphaToolQueue(ledger, store, model, binding.stream(), config, memory, () -> knownSeq);
    this.forced.addAll(store.urgent());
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
    if (key.startsWith("msg:")) queue.register(store.task(key));
    else {
      var command = ledger.find(key);
      if (AlphaControl.CORRECTIONS.equals(command.path())) queue.correct(command);
    }
  }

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
        queue.interruptUnless(id);
      }
      store.consumeCritical(source.id(), eligibleTargets);
      forced.addAll(eligibleTargets);
    }
  }

  /** 失效命令已受理时废弃尚未提交的模型现场，防止迟到结果沿用旧权限。 */
  void invalidate() throws SQLException {
    queue.interruptUnless(null);
  }

  /** 已确认的本地变更为后续读取设置最低可接受的水位。 */
  void noteChange(long seq) { knownSeq = Math.max(knownSeq, seq); }

  /**
   * 独立按时间推进游标。调度、提交和渠道发送都不等待网络，也不触发发前查询。
   * @throws SQLException 账本无法保存被撤销的分支
   * @throws InterruptedException 会话已中断
   */
  private void pollChanges() throws SQLException, InterruptedException {
    if (page!=null) {
      if (!page.isDone()) return;
      AlphaEvidence.Page result;
      try { result=page.get(); }
      catch (java.util.concurrent.ExecutionException e) {
        if (e.getCause() instanceof AlphaSession.Fatal fatal) throw fatal;
        throw new IllegalStateException("变更读取失败",e.getCause());
      }
      page=null;
      if (result!=null) {
        for (var change:result.changes()) queue.invalidateChanged(change);
        cursor=result.next();
        noteChange(cursor);
        through=cursor<result.through() ? result.through() : null;
      }
      nextPoll=System.nanoTime()+(result==null ? 1_000_000_000L : through==null ? 250_000_000L : 0L);
    }
    if (System.nanoTime()>=nextPoll) {
      long after=cursor;
      Long end=through;
      page=executor.submit(() -> evidence.poll(after,end));
    }
  }

  /** 判断前台是否没有任何可立即执行、正在推理或等待推理槽的工作。 */
  boolean idle() throws SQLException {
    if (queue.busy()) return false;
    Instant now = Instant.now();
    return store.openTasks().stream().filter(this::allowed)
        .noneMatch(task -> task.ingest().equals("PENDING")
            || (task.ingest().equals("DURABLE") && task.eligible(now)));
  }

  /**
   * 推进步骤、到期和下一次模型调用，模型在独立线程等待网络。
   * @param dreaming 与前台共享模型槽的后台整理器
   * @throws SQLException 读取或提交步骤失败
   * @throws InterruptedException 会话被中断
   */
  void tick(AlphaDreaming dreaming) throws SQLException, InterruptedException {
    pollChanges();
    Instant now = Instant.now();
    preempt();
    var candidates = new ArrayList<Task>();
    for (Task task : store.openTasks().stream().filter(this::allowed).sorted(ARRIVAL).toList()) {
      if (!task.ingest().equals("DURABLE")) continue;
      // 旧账本没有工具分支的提交边界，保留原动作交付，不替旧任务重新生成。
      var route = store.route(task.id());
      if (route == null || !"alpha-tools/1".equals(route.path("protocol").asText())) continue;
      if (task.expired(now)) {
        queue.expire(task);
        clearUrgency(task.id());
      } else if (task.eligible(now)) {
        if (task.type().equals("nudge")) queue.attach(task, related(task));
        else candidates.add(task);
      }
    }
    // 预约和受信延时任务可能在无新入站时就绪，必须在判断槽占用前撤销后台资格。
    if (!candidates.isEmpty() && dreaming.ownsSlot()) dreaming.preempt();
    if (!dreaming.ownsSlot() && !store.pendingInvalidation()) {
      for (String id : List.copyOf(forced)) if (!store.task(id).open()) clearUrgency(id);
      queue.tick(candidates, forced, this::related);
    }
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

  /** 已完成或终止的加急不再占据优先位置。 */
  private void clearUrgency(String id) throws SQLException {
    if (forced.remove(id)) store.clearUrgency(id);
  }


  /** 关闭时撤销未提交调用，持久化已经消耗的预算。 */
  @Override public void close() throws SQLException {
    if (page!=null) page.cancel(true);
    queue.interruptUnless(null);
  }
}
