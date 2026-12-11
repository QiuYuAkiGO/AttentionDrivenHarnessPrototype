package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 阶段 3B 专用回环 OpenAI 兼容模型桩，支持 {@code score_batch}、{@code dream_analyze}、
 * {@code dream_organize} 与 {@code execute}，并可按操作名阻塞门栓以验证单推理槽与前台抢占让出。
 */
final class Stage3BMockCloudServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = AlphaProcessHarness.MAPPER;

    /**
     * 记录发往模型端点的单次 HTTP 请求快照。
     *
     * @param rawBody   原始请求体文本
     * @param body      解析后的 JSON 请求体
     * @param operation 后缀载荷中的 {@code operation}
     * @param payload   解析后的后缀协议载荷
     */
    record RecordedModelCall(String rawBody, JsonNode body, String operation, JsonNode payload) {}

    /**
     * 预设归类规则。
     *
     * @param classification {@code FACT}、{@code QUESTION} 或 {@code MIXED}
     * @param factSpans      {@code MIXED} 零基半开码点区间
     */
    record ClassificationRule(String classification, List<int[]> factSpans) {}

    private final HttpServer server;
    private final List<RecordedModelCall> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger maxConcurrent = new AtomicInteger(0);

    private final Map<String, ClassificationRule> classificationBySubstr = new ConcurrentHashMap<>();
    private final Map<String, Queue<String>> scriptedByOperation = new ConcurrentHashMap<>();
    private final Map<String, Function<JsonNode, String>> dynamicHandlers = new ConcurrentHashMap<>();

    private volatile String heldOperation;
    private volatile CountDownLatch heldEnteredLatch;
    private volatile CountDownLatch heldReleaseLatch;
    private volatile long heldTimeoutSeconds = 60L;
    private final AtomicInteger heldCount = new AtomicInteger(0);

    /**
     * 启动绑定到回环随机端口的阶段 3B 模拟模型服务器。
     *
     * @throws IOException 端口绑定失败时抛出
     */
    Stage3BMockCloudServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.createContext("/chat/completions", this::handleChatCompletions);
        this.server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions";
    }

    void setClassification(String needle, String classification, List<int[]> factSpans) {
        classificationBySubstr.put(needle, new ClassificationRule(classification, factSpans));
    }

    void enqueueRawResponse(String operation, String content) {
        scriptedByOperation.computeIfAbsent(operation, k -> new ConcurrentLinkedQueue<>()).add(content);
    }

    void setHandler(String operation, Function<JsonNode, String> handler) {
        dynamicHandlers.put(operation, handler);
    }

    /**
     * 配置门栓以阻塞首次命中指定 {@code operation} 的模型调用（例如 {@code execute} 或 {@code dream_analyze}）。
     *
     * @param operation    目标操作名
     * @param enteredLatch 进入该调用时触发的门栓
     * @param releaseLatch 释放该调用的门栓
     */
    void holdFirstOperation(String operation, CountDownLatch enteredLatch, CountDownLatch releaseLatch) {
        holdFirstOperation(operation, enteredLatch, releaseLatch, 60L);
    }

    /**
     * 配置门栓以阻塞首次命中指定 {@code operation} 的模型调用并指定最长挂起秒数（用于严格抢占取消验证）。
     *
     * @param operation      目标操作名
     * @param enteredLatch   进入该调用时触发的门栓
     * @param releaseLatch   释放该调用的门栓
     * @param timeoutSeconds 未显式放行时的最长挂起秒数（应远大于前台断言窗口）
     */
    void holdFirstOperation(
            String operation, CountDownLatch enteredLatch, CountDownLatch releaseLatch, long timeoutSeconds) {
        this.heldOperation = operation;
        this.heldEnteredLatch = enteredLatch;
        this.heldReleaseLatch = releaseLatch;
        this.heldTimeoutSeconds = timeoutSeconds;
        this.heldCount.set(0);
    }

    List<RecordedModelCall> calls() {
        return List.copyOf(calls);
    }

    List<RecordedModelCall> callsFor(String operation) {
        return calls.stream().filter(c -> operation.equals(c.operation())).toList();
    }

    int maxConcurrentCalls() {
        return maxConcurrent.get();
    }

    private void handleChatCompletions(HttpExchange exchange) throws IOException {
        int current = inFlight.incrementAndGet();
        // 原子记录在途最大并发数，验证前后台共用全局单推理槽。
        maxConcurrent.accumulateAndGet(current, Math::max);
        try {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode body = MAPPER.readTree(raw);
            JsonNode payload = findOperationPayload(body.path("messages"));
            String operation = payload.path("operation").asText("unknown");
            calls.add(new RecordedModelCall(raw, body, operation, payload));

            if (operation.equals(heldOperation) && heldCount.incrementAndGet() == 1 && heldReleaseLatch != null) {
                if (heldEnteredLatch != null) {
                    heldEnteredLatch.countDown();
                }
                heldReleaseLatch.await(heldTimeoutSeconds, TimeUnit.SECONDS);
            }

            String assistantContent;
            Queue<String> queue = scriptedByOperation.get(operation);
            String scripted = queue == null ? null : queue.poll();
            if (scripted != null) {
                assistantContent = scripted;
            } else if (dynamicHandlers.containsKey(operation)) {
                assistantContent = dynamicHandlers.get(operation).apply(payload);
            } else {
                assistantContent = defaultResponseFor(operation, payload);
            }

            if (body.path("stream").asBoolean(false)) {
                sendStreamResponse(exchange, assistantContent);
            } else {
                sendJsonResponse(exchange, assistantContent);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            inFlight.decrementAndGet();
            exchange.close();
        }
    }

    private String defaultResponseFor(String operation, JsonNode payload) {
        return switch (operation) {
            case "score_batch" -> buildScoreBatch(payload.path("input"));
            case "select_topics" -> buildSelectTopics(payload);
            case "assess_coverage" -> buildAssessCoverage(payload);
            case "dream_analyze" -> buildDreamAnalyze(payload);
            case "dream_organize" -> buildDreamOrganize(payload);
            default -> buildExecute(payload);
        };
    }

    /**
     * 为合流后的 3A {@code select_topics} 步骤构造合法选页回包，供 QUESTION 顺利进入后续 {@code execute}。
     *
     * @param payload 请求协议载荷
     * @return 合法选页 JSON
     */
    private String buildSelectTopics(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode parts = root.putArray("parts");
        ObjectNode p = parts.addObject();
        p.put("id", "p1");
        p.put("text", payload.path("input").path("question").asText("问题"));
        ArrayNode pages = p.putArray("pages");
        JsonNode entries = payload.path("input").path("index_entries");
        if (!entries.isArray()) {
            entries = payload.path("input").path("topics");
        }
        if (entries.isArray() && !entries.isEmpty()) {
            String first = entries.get(0).path("name").asText("");
            if (!first.isBlank()) {
                pages.add(first);
            }
        }
        return root.toString();
    }

    /**
     * 为合流后的 3A {@code assess_coverage} 步骤构造合法覆盖评估回包，复用已读专题或增量避免误报校验失败。
     *
     * @param payload 请求协议载荷
     * @return 合法覆盖评估 JSON
     */
    private String buildAssessCoverage(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode parts = root.putArray("parts");
        JsonNode input = payload.path("input");
        JsonNode inParts = input.path("parts");
        java.util.List<String> partIds = new java.util.ArrayList<>();
        if (inParts.isArray() && !inParts.isEmpty()) {
            for (JsonNode ip : inParts) {
                partIds.add(ip.path("id").asText("p1"));
            }
        } else {
            partIds.add("p1");
        }
        JsonNode pages = input.path("pages");
        JsonNode deltas = input.path("deltas");
        if (!deltas.isArray()) {
            deltas = input.path("delta_records");
        }
        for (String pid : partIds) {
            ObjectNode p = parts.addObject();
            p.put("id", pid);
            if (pages.isArray() && !pages.isEmpty() && pages.get(0).path("facts").isArray()
                    && !pages.get(0).path("facts").isEmpty()) {
                p.put("state", "SUPPORTED");
                ArrayNode facts = p.putArray("facts");
                ObjectNode f = facts.addObject();
                f.put("name", pages.get(0).path("name").asText(""));
                f.put("fact_index", 0);
                p.putArray("delta_refs");
                p.putNull("gap");
            } else if (deltas.isArray() && !deltas.isEmpty()) {
                p.put("state", "SUPPORTED");
                p.putArray("facts");
                ArrayNode drefs = p.putArray("delta_refs");
                for (JsonNode d : deltas) {
                    ObjectNode ref = drefs.addObject();
                    ref.put("record_id", d.path("record_id").asText(""));
                    ref.put("revision", d.path("revision").asLong(1L));
                }
                p.putNull("gap");
            } else {
                p.put("state", "GAP");
                p.putArray("facts");
                p.putArray("delta_refs");
                p.put("gap", "缺少当前原文证据");
            }
        }
        return root.toString();
    }

    private String buildScoreBatch(JsonNode input) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode scores = root.putArray("scores");
        JsonNode candidates = input.has("candidates") ? input.path("candidates") : input.path("targets");
        if (candidates.isArray()) {
            for (JsonNode cand : candidates) {
                String id = cand.has("eventId") ? cand.path("eventId").asText() : cand.path("id").asText("");
                String content = cand.path("text").asText(cand.path("content").asText(cand.toString()));
                ClassificationRule rule = matchRule(id, content);
                ObjectNode item = scores.addObject();
                item.put("eventId", id);
                item.put("id", id);
                item.put("baseImportance", 85);
                item.put("baseUrgency", 85);
                item.put("importanceRatePerMin", 0.0);
                item.put("urgencyRatePerMin", 0.0);
                item.put("validMinutes", 10);
                item.put("rationale", "mock-cloud-score");
                item.put("classification", rule.classification());
                if ("MIXED".equals(rule.classification())) {
                    ArrayNode spans = item.putArray("fact_spans");
                    for (int[] sp : rule.factSpans()) {
                        ArrayNode pair = spans.addArray();
                        pair.add(sp[0]);
                        pair.add(sp[1]);
                    }
                }
            }
        }
        return root.toString();
    }

    private ClassificationRule matchRule(String id, String content) {
        for (Map.Entry<String, ClassificationRule> e : classificationBySubstr.entrySet()) {
            if (id.contains(e.getKey()) || content.contains(e.getKey())) {
                return e.getValue();
            }
        }
        if (content.contains("?") || content.contains("？")) {
            return new ClassificationRule("QUESTION", List.of());
        }
        return new ClassificationRule("FACT", List.of());
    }

    private String buildDreamAnalyze(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode notes = root.putArray("notes");
        ArrayNode refs = collectRecordRefs(payload.path("input"));
        if (!refs.isEmpty()) {
            ObjectNode note = notes.addObject();
            note.put("text", "本批已核验事实摘要");
            note.set("refs", refs);
        }
        return root.toString();
    }

    private String buildDreamOrganize(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode pages = root.putArray("pages");
        ArrayNode refs = collectRecordRefs(payload.path("input"));
        if (!refs.isEmpty()) {
            ObjectNode page = pages.addObject();
            page.put("name", "ops-notes");
            page.put("title", "运维记录");
            page.put("description", "记录本受众已确认的运维与日程事实");
            ArrayNode facts = page.putArray("facts");
            ObjectNode f = facts.addObject();
            f.put("text", "本批已核验事实汇总");
            f.set("refs", refs);
            page.putArray("links");
        }
        return root.toString();
    }

    private String buildExecute(JsonNode payload) {
        JsonNode input = payload.path("input");
        JsonNode target = input.has("target") ? input.path("target") : input.path("focus");
        String eventId = target.has("eventId") ? target.path("eventId").asText() : target.path("id").asText("");
        ObjectNode out = MAPPER.createObjectNode();
        out.put("eventId", eventId);
        out.put("kind", "notify");
        out.put("index", 0);
        out.put("value", "前台已处理完成");
        out.put("checkpoint", "notified");
        out.set("source_refs", collectRecordRefs(input));
        return out.toString();
    }

    private ArrayNode collectRecordRefs(JsonNode node) {
        ArrayNode out = MAPPER.createArrayNode();
        collectRecursive(node, out);
        return out;
    }

    private void collectRecursive(JsonNode node, ArrayNode out) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            if (node.has("record_id") && node.has("revision") && node.get("record_id").isTextual()) {
                String rid = node.get("record_id").asText();
                long rev = node.get("revision").asLong(1L);
                boolean dup = false;
                for (JsonNode ex : out) {
                    if (rid.equals(ex.path("record_id").asText()) && rev == ex.path("revision").asLong()) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) {
                    ObjectNode r = out.addObject();
                    r.put("record_id", rid);
                    r.put("revision", rev);
                }
            }
            node.fields().forEachRemaining(e -> collectRecursive(e.getValue(), out));
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectRecursive(child, out);
            }
        }
    }

    private static JsonNode findOperationPayload(JsonNode messages) {
        if (messages == null || !messages.isArray()) {
            return MAPPER.createObjectNode();
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            String content = messages.get(i).path("content").asText("");
            try {
                JsonNode parsed = MAPPER.readTree(content);
                if (parsed.has("operation")) {
                    return parsed;
                }
            } catch (IOException ignored) {
                // 非 JSON 消息跳过。
            }
        }
        return MAPPER.createObjectNode();
    }

    private static void sendJsonResponse(HttpExchange exchange, String assistantContent) throws IOException {
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("id", "chatcmpl-stage3b");
        resp.put("object", "chat.completion");
        ArrayNode choices = resp.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        ObjectNode msg = choice.putObject("message");
        msg.put("role", "assistant");
        msg.put("content", assistantContent);
        choice.put("finish_reason", "stop");
        byte[] bytes = resp.toString().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendStreamResponse(HttpExchange exchange, String assistantContent) throws IOException {
        ObjectNode chunk = MAPPER.createObjectNode();
        chunk.put("id", "chatcmpl-stage3b-stream");
        chunk.put("object", "chat.completion.chunk");
        ArrayNode choices = chunk.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        choice.putObject("delta").put("content", assistantContent);
        String sse = "data: " + chunk + "\n\ndata: [DONE]\n\n";
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
