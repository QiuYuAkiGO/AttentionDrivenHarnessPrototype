package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 受众固定的 CITE 回读和变更核对，所有模型和发送路径共用。 */
final class AlphaEvidence {
  /** 标识 Memory 流内的精确记录修订。 */
  record Ref(String id, long revision) {
    /** 把本地引用转换为 Memory 精确引用结构。 */
    ObjectNode json() { return Json.obj("record_id", id, "revision", revision); }

    /** 解析已经过边界验证的引用。 */
    static Ref read(JsonNode json) {
      return new Ref(json.path("record_id").asText(), json.path("revision").asLong());
    }
  }

  /** 一批独立读取的水位及其中合格的精确引用。 */
  record Batch(long seq, Set<Ref> refs) {}

  /** 单次稳定读取的可引用记录、最低读取水位及补查到达的变更水位。 */
  record Snapshot(Map<Ref, JsonNode> items, List<Batch> batches, long through) {
    /** 用各批原始水位中的最早者标记本次复核。 */
    long readSeq() { return batches.stream().mapToLong(Batch::seq).min().orElse(through); }

    /** 将模型能看到的记录限制为可引用文本和精确引用。 */
    List<JsonNode> modelItems(Set<Ref> desired) {
      var rows = new ArrayList<JsonNode>();
      for (var ref : desired) {
        var item = items.get(ref);
        if (item != null) rows.add(Json.obj("ref", ref.json(), "text", item.path("text"),
            "source_refs", item.path("source_refs")));
      }
      return rows;
    }
  }

  private final AlphaMemory memory;
  private final String stream;

  /** 所有回读和变更页均绑定到启动握手确认的流。 */
  AlphaEvidence(AlphaMemory memory, String stream) {
    this.memory = memory;
    this.stream = stream;
  }

  /** 按快照核对当前修订和必要的上游来源，不能确认时返回空值。 */
  Snapshot read(ObjectNode context, Set<Ref> requested, Instant now, long knownSeq)
      throws InterruptedException {
    return read(context, requested, now, knownSeq, 16384, () -> {});
  }

  /** 回读可指定只取权威元数据所需的最短窗口，并统计实际重试。 */
  Snapshot read(ObjectNode context, Set<Ref> requested, Instant now, long knownSeq,
      int length, Runnable attempt) throws InterruptedException {
    Snapshot first = readSnapshot(context, requested, now, knownSeq, length, attempt);
    // 如果读取期间有相关变更，重新读取一次。仍在变化时让调用方暂缓使用内容。
    return first != null ? first : readSnapshot(context, requested, now, knownSeq, length, attempt);
  }

  /** 分批读取已知 ID，并补齐派生项的全部原始依赖。 */
  private Snapshot readSnapshot(ObjectNode context, Set<Ref> requested, Instant now, long knownSeq,
      int length, Runnable attempt)
      throws InterruptedException {
    var found = new LinkedHashMap<Ref, JsonNode>();
    var pending = new LinkedHashSet<>(requested);
    var seen = new LinkedHashSet<Ref>();
    var batches = new ArrayList<Batch>();
    long oldest = Long.MAX_VALUE;
    long latest = knownSeq;
    while (!pending.isEmpty()) {
      var refs = new ArrayList<>(pending);
      pending.clear();
      for (int start = 0; start < refs.size(); start += 128) {
        var batch = refs.subList(start, Math.min(start + 128, refs.size()));
        seen.addAll(batch);
        var ids = batch.stream().map(Ref::id).distinct().map(id -> Json.obj("record_id", id)).toList();
        attempt.run();
        var response = memory.read(Json.obj("context", context, "targets", ids, "kind", "HISTORY",
            "use", "CITE", "length", length, "as_of_valid", now.toString()));
        var body = response.body();
        if (response.status() != 200 || !sameStream(body)
            || !AlphaMemory.integer(body.path("read_seq"), knownSeq) || !body.path("items").isArray())
          return null;
        long seq = body.path("read_seq").longValue();
        oldest = Math.min(oldest, seq);
        latest = Math.max(latest, seq);
        var accepted = new LinkedHashSet<Ref>();
        for (var item : body.path("items")) {
          var ref = Ref.read(item.path("ref"));
          if (!batch.contains(ref) || !eligible(item, context.path("conversation_id").asText())) continue;
          found.put(ref, item);
          accepted.add(ref);
          for (Ref dependency : dependencies(item)) if (!seen.contains(dependency)) pending.add(dependency);
        }
        batches.add(new Batch(seq, accepted));
      }
      pending.removeAll(seen);
    }

    long from = oldest == Long.MAX_VALUE ? latest : oldest;
    long through = changes(from, seen);
    if (through < latest) return null;
    // Omit an entire derived record if any dependency failed current authorization.
    boolean removed;
    do {
      removed = found.entrySet().removeIf(row -> !found.keySet().containsAll(dependencies(row.getValue())));
    } while (removed);
    var certified = new ArrayList<Batch>();
    for (Batch batch : batches) {
      batch.refs().retainAll(found.keySet());
      certified.add(new Batch(batch.seq(), Set.copyOf(batch.refs())));
    }
    return new Snapshot(Map.copyOf(found), List.copyOf(certified), through);
  }

  /** Follow a stable changes window and reject a read with relevant post-snapshot activity. */
  private long changes(long after, Set<Ref> refs) throws InterruptedException {
    Set<String> ids = new java.util.HashSet<>();
    refs.forEach(ref -> ids.add(ref.id()));
    Long through = null;
    long cursor = after;
    do {
      var response = memory.changes(stream, cursor, through);
      var body = response.body();
      if ("STREAM_CHANGED".equals(response.code()))
        throw new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", "stream_id");
      if (response.status() != 200 || !sameStream(body) || !body.path("items").isArray()
          || !AlphaMemory.integer(body.path("through"), cursor)
          || !AlphaMemory.integer(body.path("next_after"), cursor)) return -1;
      long boundary = body.path("through").longValue();
      long next = body.path("next_after").longValue();
      if ((through != null && through != boundary) || next > boundary || (next == cursor && next < boundary))
        return -1;
      through = boundary;
      for (var item : body.path("items")) {
        if (!AlphaMemory.integer(item.path("seq"), cursor + 1) || item.path("seq").longValue() > next)
          return -1;
        if (ids.contains(item.path("record_id").asText())) return -1;
      }
      cursor = next;
    } while (cursor < through);
    return through;
  }

  /** 独立变更游标的一页。固定上界直到本窗口内所有页均被消费。 */
  record Page(long next, long through, List<JsonNode> changes) {}

  /**
   * 拉取同流下一页，只接收递增的变更标识，不在此处读取任何原文。
   * @param after 已消费的序号
   * @param through 第一次调用传空值，后续沿用服务给定的固定上界
   * @return 校验后的变更页，暂时不可用时返回空值并保留原游标
   * @throws InterruptedException 当前会话已取消
   */
  Page poll(long after, Long through) throws InterruptedException {
    var reply=memory.changes(stream,after,through);
    var body=reply.body();
    if ("STREAM_CHANGED".equals(reply.code()))
      throw new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH","stream_id");
    if (reply.status()!=200 || !sameStream(body) || !body.path("items").isArray()
        || !AlphaMemory.integer(body.path("next_after"),after)
        || !AlphaMemory.integer(body.path("through"),after)) return null;
    long next=body.get("next_after").longValue(), end=body.get("through").longValue();
    if (next>end || next==after && next<end || through!=null && through!=end) return null;
    long previous=after;
    var changes=new ArrayList<JsonNode>();
    for (var item:body.get("items")) {
      if (!AlphaMemory.integer(item.path("seq"),previous+1) || item.get("seq").longValue()>next)
        return null;
      previous=item.get("seq").longValue();
      changes.add(item);
    }
    return new Page(next,end,List.copyOf(changes));
  }

  /** Verify that a successful HTTP envelope belongs to the bound stream. */
  private boolean sameStream(JsonNode body) {
    String actual = body.path("stream_id").asText();
    if (!actual.isEmpty() && !stream.equals(actual))
      throw new AlphaSession.Fatal("MEMORY_IDENTITY_MISMATCH", "stream_id");
    return stream.equals(actual);
  }

  /** Require current audience authorization and valid evidence markers. */
  static boolean eligible(JsonNode item, String audience) {
    return item.path("status").asText().equals("ONLINE")
        && item.path("citation_scope").asText().equals(audience) && item.path("text").isTextual()
        && (!item.has("assertion_active") || item.path("assertion_active").asBoolean(false))
        && (!item.has("evidence_active") || item.path("evidence_active").asBoolean(false))
        && item.path("source_refs").isArray();
  }

  /** Collect the authoritative dependency chain from a returned record. */
  static Set<Ref> dependencies(JsonNode item) {
    var refs = new LinkedHashSet<Ref>();
    for (var ref : item.path("source_refs")) refs.add(Ref.read(ref));
    return refs;
  }

  /** Serialize stable, deduplicated references for the outbox. */
  static ArrayNode json(Set<Ref> refs) {
    var result = Json.M.createArrayNode();
    refs.forEach(ref -> result.add(ref.json()));
    return result;
  }
}
