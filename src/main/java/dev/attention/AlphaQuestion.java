package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/** 文档优先问答。仅把已知来源和经核验的缺口搜索结果交给作答模型。 */
final class AlphaQuestion {
  /** 本问冻结的受众内事实修订。未知长度的记录不能进入有界增量。 */
  record Change(AlphaEvidence.Ref ref, Integer codepoints, List<JsonNode> spans) {}

  /** 存储提供固定边界、页面代及边界内可作证的事实集合。 */
  record Input(AlphaQuestionTopics.Generation generation, List<Change> pending,
      Map<AlphaEvidence.Ref, Change> allowed, boolean undetermined) {}

  /** 已为本问保留的增量正文及额度之外仍可能有关的变更。 */
  record DeltaPlan(List<Change> reads, boolean omitted) {}

  /** 可交付结果以及最终入队需要复核的全部引文和输入依赖。 */
  record Result(JsonNode answer, ObjectNode route, Set<AlphaEvidence.Ref> evidence,
      Set<AlphaEvidence.Ref> dependencies) {}

  /** 选页阶段确定的原始问题。 */
  private record Part(String id, String text, List<String> pages) {
    /** 向后续步骤转交原有子问题和其获准专题。 */
    ObjectNode json() { return Json.obj("id", id, "text", text, "pages", pages); }
  }

  /** 支持一个子问题的已核验证据，以及仍需搜索的局部缺口。 */
  private record Basis(Set<AlphaEvidence.Ref> document, Set<AlphaEvidence.Ref> delta,
      Set<AlphaEvidence.Ref> nativeRefs, String gap) {
    /** 汇集可归于此答案的精确原文。 */
    Set<AlphaEvidence.Ref> refs() {
      var refs = new LinkedHashSet<>(document);
      refs.addAll(delta);
      refs.addAll(nativeRefs);
      return refs;
    }

    /** 输出在本问实际使用的依据类别。 */
    String label() {
      if (!nativeRefs.isEmpty()) return "NATIVE";
      if (!document.isEmpty()) return delta.isEmpty() ? "DOCUMENT" : "BOTH";
      return delta.isEmpty() ? "UNKNOWN" : "DELTA";
    }
  }

  private final AlphaQuestionMemory memory;
  private final AlphaModel model;
  private final AlphaQuestionTopics topics;
  private final ObjectNode target;
  private final ObjectNode promptContext;
  private final Input input;
  private final DeltaPlan plan;
  private final int attempts;
  private final String retrievalMode;
  private final JsonNode prior;
  private final LinkedHashMap<AlphaEvidence.Ref, JsonNode> bodies = new LinkedHashMap<>();
  private final Set<AlphaEvidence.Ref> dependencies = new LinkedHashSet<>();
  private final LinkedHashMap<String, List<String>> queries = new LinkedHashMap<>();
  private final ArrayList<ObjectNode> calls = new ArrayList<>();
  private boolean omittedDelta;

  /** 固定一次问答运行所能访问的材料与模型配置。 */
  AlphaQuestion(AlphaQuestionMemory memory, AlphaModel model, ObjectNode target, ObjectNode promptContext,
      Input input, DeltaPlan plan, int attempts, String retrievalMode, JsonNode prior) {
    this.memory = memory;
    this.model = model;
    this.target = target;
    this.promptContext = promptContext;
    this.input = input;
    this.plan = plan;
    this.omittedDelta = plan.omitted();
    this.attempts = attempts;
    this.retrievalMode = retrievalMode;
    this.prior = prior == null ? Json.obj() : prior;
    this.topics = new AlphaQuestionTopics(input.generation(), memory, input.allowed().keySet());
  }

  /** 无可复核的初始现场时，报告可重试并保留待处理。 */
  static ObjectNode retryable() {
    return Json.obj("generation_id", null, "parts", List.of(), "answer_status", "RETRYABLE",
        "path", "UNRESOLVED", "page_read_calls", 0, "source_read_calls", 0, "delta_read_calls", 0,
        "recall_calls", 0, "cards_calls", 0, "delta_records", 0, "delta_codepoints", 0);
  }

  /** 在前台推理槽内完成选页、覆盖判定、缺口补证和回答。 */
  Result run() throws InterruptedException {
    long started = System.nanoTime();
    var route = Json.obj("generation_id", input.generation() == null ? null : input.generation().id(),
        "retrieval_mode", retrievalMode);
    var parts = route.putArray("parts");
    try {
      var index = topics.index();
      var names = new HashSet<String>();
      index.forEach(entry -> names.add(entry.path("name").asText()));
      var question = target.path("text").asText();
      var selected = ask("select_topics", Json.obj("question", question, "as_of_valid", memory.asOf(),
          "index_entries", index), result -> select(result, names));
      var delta = readDelta();
      var pages = loadPages(selected);
      var initial = assess(selected, pages, delta);
      var resolved = new LinkedHashMap<String, Basis>();
      var available = new LinkedHashSet<AlphaEvidence.Ref>();
      var queryCache = new LinkedHashMap<String, Set<AlphaEvidence.Ref>>();
      for (Part part : selected) {
        Basis basis = initial.get(part.id());
        if (basis.gap() != null) {
          String query = cap(part.text().equals(basis.gap()) ? part.text() : part.text() + "\n" + basis.gap(), 256);
          queries.computeIfAbsent(query, key -> new ArrayList<>()).add(part.id());
          Set<AlphaEvidence.Ref> candidates = queryCache.get(query);
          if (candidates == null) {
            candidates = nativeCandidates(query);
            queryCache.put(query, candidates);
          }
          if (!candidates.isEmpty()) {
            var combined = new LinkedHashSet<>(delta);
            combined.addAll(candidates);
            Basis after = assess(List.of(part), pages, combined).get(part.id());
            var nativeUsed = new LinkedHashSet<>(after.delta());
            nativeUsed.retainAll(candidates);
            nativeUsed.removeAll(delta);
            var deltaUsed = new LinkedHashSet<>(after.delta());
            deltaUsed.retainAll(delta);
            basis = new Basis(after.document(), deltaUsed, nativeUsed, after.gap());
          }
        }
        resolved.put(part.id(), basis);
        available.addAll(basis.refs());
      }
      dependencies.addAll(topics.pageDependencies());
      var evidence = available.stream().map(ref -> {
        var item = evidenceText(ref);
        return Json.obj("ref", ref.json(), "text", item.path("text"));
      }).toList();
      var out = ask("execute", Json.obj("target", target, "evidence", evidence,
          "parts", selected.stream().map(part -> Json.obj("id", part.id(), "text", part.text(),
              "gap", resolved.get(part.id()).gap())).toList()), result -> validateAnswer(result, available, target.path("eventId").textValue()));
      var cited = Set.copyOf(AlphaQuestionTopics.references(out.path("source_refs")));
      int supported = 0;
      boolean usedDelta = false;
      for (Part part : selected) {
        var basis = resolved.get(part.id());
        var used = intersect(basis, cited);
        parts.add(Json.obj("id", part.id(), "basis", used.label(), "refs", AlphaEvidence.json(used.refs())));
        usedDelta |= !used.delta().isEmpty();
        if (basis.gap() == null && !used.refs().isEmpty()) supported++;
      }
      String status = supported == selected.size() ? "KNOWN" : cited.isEmpty() ? "INSUFFICIENT" : "PARTIAL";
      route.put("answer_status", status);
      memory.counts(route);
      String path = route.path("recall_calls").asInt() > 0 ? "NATIVE_GAP" : usedDelta ? "USED_DELTA"
          : status.equals("KNOWN") ? (route.path("delta_records").asInt() > 0 ? "CHECKED_DELTA" : "DOC_ONLY")
          : "UNRESOLVED";
      route.put("path", path);
      return new Result(out, complete(route, started), available, Set.copyOf(dependencies));
    } catch (AlphaQuestionMemory.Unavailable | IOException | IllegalArgumentException e) {
      memory.counts(route);
      String path = route.path("recall_calls").asInt() > 0 ? "NATIVE_GAP" : "UNRESOLVED";
      return new Result(null, complete(route.put("path", path).put("answer_status", "RETRYABLE"), started),
          Set.of(), Set.of());
    }
  }

  /** 收齐该轮的物理调用计数、时延和子问题检索记录。 */
  private ObjectNode complete(ObjectNode route, long started) {
    memory.counts(route);
    route.put("foreground_elapsed_ms",
        prior.path("foreground_elapsed_ms").asLong() + (System.nanoTime() - started) / 1_000_000);
    route.set("queries", Json.M.valueToTree(queries));
    var modelCalls = route.putArray("model_calls");
    prior.path("model_calls").forEach(modelCalls::add);
    calls.forEach(modelCalls::add);
    return route;
  }

  /** 校验后续模型步骤来自合法前缀，修复使用同一冻结请求。 */
  private <T> T ask(String operation, ObjectNode request, Function<JsonNode, T> decode)
      throws IOException, InterruptedException {
    var feedback = new ArrayList<JsonNode>();
    for (int i = 0; i < attempts; i++) {
      long started = System.nanoTime();
      AlphaModel.RouteReply reply;
      try {
        reply = model.routeCall(operation, promptContext, request, feedback);
      } catch (IOException error) {
        logModel(operation, started, false, null);
        throw error;
      }
      String raw = reply.text();
      try {
        var parsed = Json.M.reader()
            .with(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
            .readTree(raw == null ? "" : raw);
        if (parsed == null || !parsed.isObject()) throw new IllegalArgumentException(operation);
        T value = decode.apply(parsed);
        logModel(operation, started, true, reply.usage());
        return value;
      } catch (IOException | IllegalArgumentException e) {
        logModel(operation, started, false, reply.usage());
        if (raw != null) feedback.add(Json.obj("role", "assistant", "content", raw));
        feedback.add(Json.obj("role", "user", "content", "输出未通过协议校验。请按同一输入返回合规的完整 JSON。"));
      }
    }
    throw new IllegalArgumentException(operation);
  }

  /** 留存阶段测量，供 T4 按实际模型调用复算。 */
  private void logModel(String operation, long started, boolean accepted, JsonNode usage) {
    calls.add(Json.obj("operation", operation, "elapsed_ms", (System.nanoTime() - started) / 1_000_000,
        "accepted", accepted, "usage", usage));
  }

  /** 严格限制选页只能从本问已验证的目录选取。 */
  private static List<Part> select(JsonNode result, Set<String> names) {
    var selected = new ArrayList<Part>();
    var ids = new HashSet<String>();
    var allPages = new HashSet<String>();
    for (var row : array(result, "parts")) {
      String id = text(row, "id");
      var namesForPart = new LinkedHashSet<String>();
      for (var page : array(row, "pages")) {
        String name = page.textValue();
        if (name == null || !names.contains(name) || !namesForPart.add(name))
          throw new IllegalArgumentException("pages");
      }
      if (row.size() != 3 || !ids.add(id)) throw new IllegalArgumentException("parts");
      allPages.addAll(namesForPart);
      selected.add(new Part(id, text(row, "text"), List.copyOf(namesForPart)));
    }
    if (result.size() != 1 || selected.isEmpty() || allPages.size() > 5) throw new IllegalArgumentException("parts");
    return selected;
  }

  /** 复核所选专题中的原文，再向模型提供对应事实行。 */
  private Map<String, JsonNode> loadPages(List<Part> selected)
      throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var pages = new LinkedHashMap<String, JsonNode>();
    var names = new LinkedHashSet<String>();
    selected.forEach(part -> names.addAll(part.pages()));
    for (var name : names) {
      var page = topics.topic(name);
      if (page == null) continue;
      var refs = new LinkedHashSet<AlphaEvidence.Ref>();
      page.path("facts").forEach(fact -> refs.addAll(AlphaQuestionTopics.references(fact.path("refs"))));
      readSources(refs);
      if (bodies.keySet().containsAll(refs)) pages.put(name, page);
    }
    return pages;
  }

  /** 按已登记的正文长度预留本问共享的增量预算，保留未读缺口。 */
  private Set<AlphaEvidence.Ref> readDelta() throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var read = new LinkedHashSet<AlphaEvidence.Ref>();
    for (var change : plan.reads()) {
      var ref = change.ref();
      int length = change.codepoints();
      var item = memory.read(List.of(ref), AlphaQuestionMemory.Use.DELTA, false, 0, length).get(ref);
      if (item != null) memory.deltaBody(ref, item.path("text").textValue());
      if (!direct(ref, item) || length != count(item.path("text").textValue())) {
        omittedDelta = true;
        continue;
      }
      bodies.put(ref, item);
      dependencies.add(ref);
      read.add(ref);
    }
    return read;
  }

  /** 从局部搜索只保留当前问题边界内、已核验的一手来源。 */
  private Set<AlphaEvidence.Ref> nativeCandidates(String query)
      throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var refs = new LinkedHashSet<AlphaEvidence.Ref>();
    for (var item : memory.recall(query)) {
      var ref = AlphaQuestionTopics.reference(item.path("ref"));
      if (ref != null && input.allowed().containsKey(ref) && direct(ref, item)) refs.add(ref);
    }
    readSources(refs);
    refs.retainAll(bodies.keySet());
    return refs;
  }

  /** 对一次覆盖判定只提供本问已验证的页和明确给定的回读原文。 */
  private Map<String, Basis> assess(List<Part> parts, Map<String, JsonNode> pages,
      Set<AlphaEvidence.Ref> delta) throws IOException, InterruptedException {
    var rows = delta.stream().map(this::evidenceText).toList();
    return ask("assess_coverage", Json.obj("question", target.path("text"), "as_of_valid", memory.asOf(),
        "parts", parts.stream().map(Part::json).toList(), "pages", pages.values(), "deltas", rows),
        result -> coverage(result, parts, pages, delta));
  }

  /** 保留已知依据，并把未读取或尚未归类的潜在冲突作为缺口。 */
  private Map<String, Basis> coverage(JsonNode result, List<Part> parts, Map<String, JsonNode> pages,
      Set<AlphaEvidence.Ref> delta) {
    var expected = new LinkedHashMap<String, Part>();
    parts.forEach(part -> expected.put(part.id(), part));
    var bases = new LinkedHashMap<String, Basis>();
    for (var row : array(result, "parts")) {
      var part = expected.remove(text(row, "id"));
      if (part == null || row.size() != 5) throw new IllegalArgumentException("parts");
      var documents = new LinkedHashSet<AlphaEvidence.Ref>();
      for (var fact : array(row, "facts")) {
        String name = text(fact, "name");
        var page = pages.get(name);
        var index = fact.path("fact_index");
        if (page == null || !part.pages().contains(name) || !AlphaMemory.integer(index, 0)
            || index.longValue() >= page.path("facts").size()) throw new IllegalArgumentException("facts");
        documents.addAll(AlphaQuestionTopics.references(page.path("facts").get(index.intValue()).path("refs")));
      }
      var rawDelta = array(row, "delta_refs");
      var refs = AlphaQuestionTopics.references(rawDelta);
      if (refs.size() != rawDelta.size() || !delta.containsAll(refs)) throw new IllegalArgumentException("delta_refs");
      String gap = switch (text(row, "state")) {
        case "SUPPORTED" -> {
          if (!row.path("gap").isNull() || documents.isEmpty() && refs.isEmpty())
            throw new IllegalArgumentException("gap");
          yield omittedDelta || input.undetermined() ? part.text() : null;
        }
        case "GAP" -> text(row, "gap");
        default -> throw new IllegalArgumentException("state");
      };
      bases.put(part.id(), new Basis(documents, new LinkedHashSet<>(refs), Set.of(), gap));
    }
    if (!expected.isEmpty() || result.size() != 1) throw new IllegalArgumentException("parts");
    return bases;
  }

  /** 仅接受合法执行正文与本问证据中的精确引文。 */
  private static JsonNode validateAnswer(JsonNode answer, Set<AlphaEvidence.Ref> available, String eventId) {
    text(answer, "value");
    var index = answer.path("index");
    if (!eventId.equals(text(answer, "eventId")) || !"notify".equals(text(answer, "kind"))
        || !AlphaMemory.integer(index, 0) || index.longValue() != 0 || !answer.hasNonNull("checkpoint"))
      throw new IllegalArgumentException("execute");
    var refs = answer.path("source_refs");
    var cited = AlphaQuestionTopics.references(refs);
    if (!refs.isMissingNode() && (!refs.isArray() || refs.size() != cited.size())
        || !available.containsAll(cited)) throw new IllegalArgumentException("source_refs");
    return answer;
  }

  /** 回读当前修订，并限制模型只能看已登记的完整一手正文。 */
  private void readSources(Set<AlphaEvidence.Ref> refs) throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var unread = refs.stream().filter(input.allowed()::containsKey).filter(ref -> !bodies.containsKey(ref)).toList();
    for (int i = 0; i < unread.size(); i += 128) {
      var batch = unread.subList(i, Math.min(i + 128, unread.size()));
      var found = memory.read(batch, AlphaQuestionMemory.Use.SOURCE, false, 0, 16384);
      for (var ref : batch) {
        var first = found.get(ref);
        if (!direct(ref, first)) continue;
        String body = readBody(ref, first, input.allowed().get(ref).codepoints());
        if (body == null) continue;
        var complete = Json.obj("text", body);
        bodies.put(ref, complete);
        dependencies.add(ref);
      }
    }
  }

  /** 原文来源读取可分窗；未知长度时需要短窗口证明确实已经到尾。 */
  private String readBody(AlphaEvidence.Ref ref, JsonNode first, Integer expected)
      throws InterruptedException, AlphaQuestionMemory.Unavailable {
    var body = new StringBuilder();
    String window = first.path("text").textValue();
    int offset = 0;
    while (true) {
      body.append(window);
      int length = count(window);
      offset += length;
      if (offset > 32768 || expected != null && offset > expected) return null;
      if (length < 16384 || expected != null && offset == expected)
        return expected == null || offset == expected ? body.toString() : null;
      var next = memory.read(List.of(ref), AlphaQuestionMemory.Use.SOURCE, false, offset, 16384).get(ref);
      if (!direct(ref, next)) return null;
      window = next.path("text").textValue();
    }
  }

  /** 对 MIXED 只把已确认的事实区间送给模型，引用仍指向完整原文。 */
  private ObjectNode evidenceText(AlphaEvidence.Ref ref) {
    String text = bodies.get(ref).path("text").asText();
    var spans = input.allowed().get(ref).spans();
    if (!spans.isEmpty()) {
      var parts = new ArrayList<String>();
      for (var interval : spans) {
        int first = text.offsetByCodePoints(0, interval.get(0).intValue());
        int last = text.offsetByCodePoints(0, interval.get(1).intValue());
        parts.add(text.substring(first, last));
      }
      text = String.join("\n", parts);
    }
    return ref.json().put("text", text);
  }

  /** 检查记录是独立一手依据，原生派生材料不得进入答案。 */
  static boolean direct(AlphaEvidence.Ref ref, JsonNode item) {
    return item != null && item.path("basis").asText().equals("direct")
        && Set.of("observation", "self_expression", "tool_attempt", "tool_result", "delivery_receipt")
            .contains(item.path("kind").asText())
        && AlphaQuestionTopics.references(item.path("source_refs")).equals(List.of(ref));
  }

  /** 输出真正被最终回答引用的依据。 */
  private static Basis intersect(Basis basis, Set<AlphaEvidence.Ref> cited) {
    var document = new LinkedHashSet<>(basis.document());
    var delta = new LinkedHashSet<>(basis.delta());
    var nativeRefs = new LinkedHashSet<>(basis.nativeRefs());
    document.retainAll(cited);
    delta.retainAll(cited);
    nativeRefs.retainAll(cited);
    return new Basis(document, delta, nativeRefs, basis.gap());
  }

  /** 限制查询的 Unicode 码点长度。 */
  private static String cap(String value, int limit) {
    return count(value) <= limit ? value : value.substring(0, value.offsetByCodePoints(0, limit));
  }

  /** 对补充平面字符保持统一的长度口径。 */
  private static int count(String text) { return text.codePointCount(0, text.length()); }

  /** 读取必填非空字符串。 */
  private static String text(JsonNode parent, String field) {
    var value = parent.path(field);
    if (!value.isTextual() || value.textValue().isBlank()) throw new IllegalArgumentException(field);
    return value.textValue();
  }

  /** 读取协议规定的数组。 */
  private static JsonNode array(JsonNode parent, String field) {
    var value = parent.path(field);
    if (!value.isArray()) throw new IllegalArgumentException(field);
    return value;
  }
}
