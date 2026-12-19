package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** 固定受众下的问答回读、搜索及实际调用计数。 */
final class AlphaQuestionMemory {
  /** 回读的业务用途决定归入哪一项实际调用计数。 */
  enum Use { PAGE, SOURCE, DELTA }

  /** Memory 不能证明取证有效，调用方应留下待重试状态。 */
  static final class Unavailable extends Exception {
    @java.io.Serial private static final long serialVersionUID = 1L;
  }

  private long deadline;

  /** 一个工具请求的多批读取共享三十秒，预留底层单次 HTTP 的两秒上限。 */
  void beginRequest() { deadline = System.nanoTime() + 30_000_000_000L; }

  /** 退避一秒后仍有时间完成一次物理读取才允许重试。 */
  boolean canRetry() { return deadline - System.nanoTime() >= 3_000_000_000L; }

  /** 超时后不再向服务发出新的读取。 */
  private void checkTime() throws Unavailable {
    if (deadline != 0 && deadline - System.nanoTime() < 2_000_000_000L) throw new Unavailable();
  }

  private final Set<AlphaEvidence.Ref> requested = java.util.concurrent.ConcurrentHashMap.newKeySet();

  /** 返回本轮已开始读取的来源和页面，包括仍在等待服务回复的批次。 */
  boolean dependsOn(String id, long revision, boolean exact) {
    for (var ref:requested) {
      if (ref.id().equals(id) && (exact ? ref.revision()==revision : ref.revision()<=revision)) return true;
    }
    return false;
  }

  private final AlphaMemory memory;
  private final String stream;
  private final ObjectNode context;
  private final Instant asOf;
  private final long minimumSeq;
  private final String profile;
  private final JsonNode prior;
  private final List<ObjectNode> calls = new CopyOnWriteArrayList<>();
  private final AtomicInteger pageCalls = new AtomicInteger();
  private final AtomicInteger sourceCalls = new AtomicInteger();
  private final AtomicInteger deltaCalls = new AtomicInteger();
  private final AtomicInteger recallCalls = new AtomicInteger();
  private final Map<AlphaEvidence.Ref, Integer> deltaBodies = new ConcurrentHashMap<>();
  private boolean cancelled;

  /** 固定本次问答的取证现场。 */
  AlphaQuestionMemory(AlphaMemory memory, String stream, ObjectNode context, Instant asOf,
      long minimumSeq, String profile, JsonNode prior) {
    this.memory = memory;
    this.stream = stream;
    this.context = context;
    this.asOf = asOf;
    this.minimumSeq = minimumSeq;
    this.profile = profile;
    this.prior = prior == null ? Json.obj() : prior;
    for (var row : this.prior.path("delta_bodies")) {
      var ref = AlphaQuestionTopics.reference(row);
      if (ref != null) deltaBodies.put(ref, row.path("codepoints").asInt());
    }
  }

  /** 使用提问的业务时刻执行所有已知引用读取。 */
  Instant asOf() { return asOf; }

  /** 批量回读已知 ID。普通取证省略修订号，页面副本回读明确指定修订。 */
  Map<AlphaEvidence.Ref, JsonNode> read(List<AlphaEvidence.Ref> refs, Use use, boolean exact,
      int start, int length) throws InterruptedException, Unavailable {
    if (refs.isEmpty()) return Map.of();
    checkTime();
    reserve(switch (use) {
      case PAGE -> pageCalls;
      case SOURCE -> sourceCalls;
      case DELTA -> deltaCalls;
    }, Integer.MAX_VALUE);
    requested.addAll(refs);
    var targets = exact ? refs.stream().map(AlphaEvidence.Ref::json).toList()
        : refs.stream().map(AlphaEvidence.Ref::id).distinct().map(id -> Json.obj("record_id", id)).toList();
    var reply = memory.read(Json.obj("context", context, "kind", "HISTORY", "use", "CITE",
        "as_of_valid", asOf, "targets", targets, "start", start, "length", length));
    calls.add(Json.obj("kind", use.name(), "status", reply.status(), "targets", targets,
        "start", start, "length", length, "read_seq", reply.body().get("read_seq")));
    var items = response(reply);
    var result = new LinkedHashMap<AlphaEvidence.Ref, JsonNode>();
    var wanted = Set.copyOf(refs);
    for (var item : items) {
      if (!AlphaEvidence.eligible(item, context.path("conversation_id").asText())) continue;
      var ref = AlphaEvidence.Ref.read(item.path("ref"));
      if (!wanted.contains(ref)) continue;
      String body = item.path("text").textValue();
      if (body.codePointCount(0, body.length()) > length || result.putIfAbsent(ref, item) != null)
        throw new Unavailable();
    }
    return result;
  }

  /** 查询局部缺口，最多五次实际 HTTP 调用。 */
  JsonNode recall(String query) throws InterruptedException, Unavailable {
    checkTime();
    if (!reserve(recallCalls, Math.max(0, 5 - prior.path("recall_calls").asInt())))
      return Json.M.createArrayNode();
    var reply = memory.recall(Json.obj("context", context, "kind", "HISTORY", "use", "CITE",
        "query", query, "as_of_valid", asOf, "profile", profile, "limit", 5));
    calls.add(Json.obj("kind", "RECALL", "status", reply.status(), "query", query,
        "read_seq", reply.body().get("read_seq")));
    return response(reply);
  }

  /** 撤销被前台抢占的问答继续发起取证调用的资格。 */
  synchronized void cancel() { cancelled = true; }

  /** 在调用前登记实际尝试，避免取消之后的迟到执行新增请求。 */
  private synchronized boolean reserve(AtomicInteger counter, int limit) throws InterruptedException {
    if (cancelled || Thread.currentThread().isInterrupted()) throw new InterruptedException();
    if (counter.get() >= limit) return false;
    counter.incrementAndGet();
    return true;
  }

  /** 同一增量引用的实际正文只计一次。 */
  void deltaBody(AlphaEvidence.Ref ref, String body) {
    deltaBodies.putIfAbsent(ref, body.codePointCount(0, body.length()));
  }

  /** 记录问答路由自身的实际 HTTP 调用及正文用量。 */
  void counts(ObjectNode route) {
    route.put("page_read_calls", prior.path("page_read_calls").asInt() + pageCalls.get())
        .put("source_read_calls", prior.path("source_read_calls").asInt() + sourceCalls.get())
        .put("delta_read_calls", prior.path("delta_read_calls").asInt() + deltaCalls.get())
        .put("recall_calls", prior.path("recall_calls").asInt() + recallCalls.get()).put("cards_calls", 0)
        .put("delta_records", deltaBodies.size())
        .put("delta_codepoints", deltaBodies.values().stream().mapToInt(Integer::intValue).sum());
    var older = java.util.stream.StreamSupport.stream(prior.path("memory_calls").spliterator(), false);
    route.set("memory_calls", Json.M.valueToTree(Stream.concat(older, calls.stream()).toList()));
    route.set("delta_bodies", Json.M.valueToTree(deltaBodies.entrySet().stream()
        .map(entry -> entry.getKey().json().put("codepoints", entry.getValue())).toList()));
  }

  /** 数据不可用与成功返回空集合有不同的重试语义。 */
  private JsonNode response(AlphaMemory.Response response) throws Unavailable {
    var body = response.body();
    if (response.status() != 200 || !stream.equals(body.path("stream_id").asText())
        || !AlphaMemory.integer(body.path("read_seq"), minimumSeq) || !body.path("items").isArray())
      throw new Unavailable();
    return body.path("items");
  }
}
