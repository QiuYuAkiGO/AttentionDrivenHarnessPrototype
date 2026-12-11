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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 阶段 3A 专用回环 OpenAI 兼容模型桩，支持分类（{@code score_batch}）、选页（{@code select_topics}）、
 * 覆盖评估（{@code assess_coverage}）、答复执行（{@code execute}）及配套 Dreaming 编排。
 */
final class Stage3AMockCloudServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = AlphaProcessHarness.MAPPER;

    /**
     * 记录单次发往模型端点的请求快照。
     *
     * @param rawBody   原始 HTTP 请求体文本
     * @param body      解析后的 JSON 请求体
     * @param operation 后缀协议载荷中的 {@code operation}
     * @param payload   解析后的协议载荷 JSON
     */
    record RecordedModelCall(String rawBody, JsonNode body, String operation, JsonNode payload) {}

    /**
     * 单条消息的预设归类结果（用于决定 {@code FACT}、{@code QUESTION} 或 {@code MIXED} 及 {@code fact_spans}）。
     *
     * @param classification 归类标签（{@code FACT}、{@code QUESTION} 或 {@code MIXED}）
     * @param factSpans      仅 {@code MIXED} 使用的零基半开码点区间列表 {@code [start, end)}
     * @param score          可选分值（默认 85）
     */
    record ClassificationRule(String classification, List<int[]> factSpans, int score) {}

    private final HttpServer server;
    private final List<RecordedModelCall> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger maxConcurrent = new AtomicInteger(0);

    private final Map<String, ClassificationRule> classificationBySubstr = new ConcurrentHashMap<>();
    private final Map<String, Queue<String>> scriptedByOperation = new ConcurrentHashMap<>();
    private final Map<String, Function<JsonNode, String>> dynamicHandlers = new ConcurrentHashMap<>();
    private volatile boolean requireJsonWordInJsonMode;
    private volatile boolean forceDeepSeekJson400;
    private final AtomicInteger jsonMode400Count = new AtomicInteger(0);

    /**
     * 启动绑定到回环随机端口的阶段 3A 模拟模型服务器。
     *
     * @throws IOException 端口绑定失败时抛出
     */
    Stage3AMockCloudServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.createContext("/chat/completions", this::handleChatCompletions);
        this.server.start();
    }

    /**
     * 返回供 {@code ATTENTION_EXEC_URL} 使用的完整回环地址。
     *
     * @return Chat Completions URL
     */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions";
    }

    /**
     * 按消息内容或事件 ID 子串预设归类结果。
     *
     * @param needle         匹配子串
     * @param classification {@code FACT}、{@code QUESTION} 或 {@code MIXED}
     * @param factSpans      {@code MIXED} 的码点区间（非 MIXED 可传空列表）
     */
    void setClassification(String needle, String classification, List<int[]> factSpans) {
        classificationBySubstr.put(needle, new ClassificationRule(classification, factSpans, 85));
    }

    /**
     * 为指定 {@code operation} 按 FIFO 队列注入原始助手回复文本（用于制造格式错误、越界页名、非法搜索指令等反例）。
     *
     * @param operation 目标操作名（如 {@code score_batch}、{@code select_topics}、{@code assess_coverage}）
     * @param content   原始回复字符串
     */
    void enqueueRawResponse(String operation, String content) {
        scriptedByOperation.computeIfAbsent(operation, k -> new ConcurrentLinkedQueue<>()).add(content);
    }

    /**
     * 为指定 {@code operation} 注册动态响应构造器，接收解析后的协议载荷 JSON。
     *
     * @param operation 目标操作名
     * @param handler   根据请求载荷生成助手回复文本的函数
     */
    void setHandler(String operation, Function<JsonNode, String> handler) {
        dynamicHandlers.put(operation, handler);
    }

    /**
     * 开启后按 DeepSeek JSON Mode 规则校验：凡 {@code response_format.type="json_object"} 的请求，
     * 其 {@code system} 或 {@code user} 消息必须包含字面量 {@code json}（不区分大小写），否则返回 HTTP 400。
     *
     * @param require 是否启用严格字面量校验
     */
    void setRequireJsonWordInJsonMode(boolean require) {
        this.requireJsonWordInJsonMode = require;
    }

    /**
     * 强制对 {@code select_topics}/{@code assess_coverage}/{@code execute} 返回 DeepSeek JSON Mode 400 错误。
     *
     * @param force 是否强制返回 400
     */
    void setForceDeepSeekJson400(boolean force) {
        this.forceDeepSeekJson400 = force;
    }

    /**
     * 返回因 JSON Mode 规则被拒绝并返回 HTTP 400 的次数。
     *
     * @return 400 拒绝计数
     */
    int jsonMode400Count() {
        return jsonMode400Count.get();
    }

    /**
     * 返回迄今记录的全部模型调用快照。
     *
     * @return 只读调用列表
     */
    List<RecordedModelCall> calls() {
        return List.copyOf(calls);
    }

    /**
     * 返回指定 {@code operation} 的全部调用快照。
     *
     * @param operation 操作名
     * @return 匹配该操作名的调用列表
     */
    List<RecordedModelCall> callsFor(String operation) {
        return calls.stream().filter(c -> operation.equals(c.operation())).toList();
    }

    /**
     * 返回观测到的最大并发在途模型调用数。
     *
     * @return 最大并发数
     */
    int maxConcurrentCalls() {
        return maxConcurrent.get();
    }

    /**
     * 处理单次 OpenAI 兼容 Chat Completions 请求。
     *
     * @param exchange HTTP 交换上下文
     * @throws IOException 网络写入异常
     */
    private void handleChatCompletions(HttpExchange exchange) throws IOException {
        int current = inFlight.incrementAndGet();
        maxConcurrent.accumulateAndGet(current, Math::max);
        try {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode body = MAPPER.readTree(raw);
            JsonNode messages = body.path("messages");
            JsonNode payload = findOperationPayload(messages);
            String operation = payload.path("operation").asText("unknown");
            calls.add(new RecordedModelCall(raw, body, operation, payload));

            boolean isJsonObjectMode = "json_object".equals(body.path("response_format").path("type").asText(""));
            if (forceDeepSeekJson400
                    && ("select_topics".equals(operation) || "assess_coverage".equals(operation) || "execute".equals(operation))) {
                jsonMode400Count.incrementAndGet();
                sendErrorResponse(exchange, 400,
                        "{\"error\":{\"message\":\"Prompt must contain the word 'json' in some form, to use 'response_format' of type 'json_object'.\",\"type\":\"invalid_request_error\"}}");
                return;
            }
            if (requireJsonWordInJsonMode && isJsonObjectMode && !containsJsonWordInSystemOrUser(messages)) {
                jsonMode400Count.incrementAndGet();
                sendErrorResponse(exchange, 400,
                        "{\"error\":{\"message\":\"Prompt must contain the word 'json' in some form, to use 'response_format' of type 'json_object'.\",\"type\":\"invalid_request_error\"}}");
                return;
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
        } finally {
            inFlight.decrementAndGet();
            exchange.close();
        }
    }

    /**
     * 为未显式注册处理器的操作生成符合契约结构的默认响应。
     *
     * @param operation 操作名
     * @param payload   请求协议载荷
     * @return JSON 文本响应
     */
    private String defaultResponseFor(String operation, JsonNode payload) {
        return switch (operation) {
            case "score_batch" -> buildScoreBatch(payload.path("input"));
            case "select_topics" -> buildDefaultSelectTopics(payload);
            case "assess_coverage" -> buildDefaultAssessCoverage(payload);
            case "dream_analyze" -> buildDefaultDreamAnalyze(payload);
            case "dream_organize" -> buildDefaultDreamOrganize(payload);
            default -> buildDefaultExecute(payload);
        };
    }

    private String buildScoreBatch(JsonNode input) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode scores = root.putArray("scores");
        JsonNode candidates = input.has("candidates") ? input.path("candidates") : input.path("targets");
        if (candidates.isArray()) {
            for (JsonNode cand : candidates) {
                String id = cand.has("eventId") ? cand.path("eventId").asText() : cand.path("id").asText("");
                String content = cand.path("text").asText(cand.path("content").asText(cand.toString()));
                ClassificationRule rule = matchClassification(id, content);
                ObjectNode item = scores.addObject();
                item.put("eventId", id);
                item.put("id", id);
                item.put("baseImportance", rule.score());
                item.put("baseUrgency", rule.score());
                item.put("importanceRatePerMin", 0.0);
                item.put("urgencyRatePerMin", 0.0);
                item.put("validMinutes", 10);
                item.put("rationale", "mock-cloud-score");
                item.put("classification", rule.classification());
                if ("MIXED".equals(rule.classification())) {
                    ArrayNode spans = item.putArray("fact_spans");
                    for (int[] span : rule.factSpans()) {
                        ArrayNode pair = spans.addArray();
                        pair.add(span[0]);
                        pair.add(span[1]);
                    }
                }
            }
        }
        return root.toString();
    }

    private ClassificationRule matchClassification(String id, String content) {
        for (Map.Entry<String, ClassificationRule> e : classificationBySubstr.entrySet()) {
            if (id.contains(e.getKey()) || content.contains(e.getKey())) {
                return e.getValue();
            }
        }
        // 默认以问号启发式区分 QUESTION 与 FACT，未显式预设时确保测试可读。
        if (content.contains("?") || content.contains("？") || content.contains("吗") || content.contains("什么") || content.contains("哪")) {
            return new ClassificationRule("QUESTION", List.of(), 85);
        }
        return new ClassificationRule("FACT", List.of(), 85);
    }

    private String buildDefaultSelectTopics(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode parts = root.putArray("parts");
        ObjectNode p = parts.addObject();
        p.put("id", "p1");
        p.put("text", payload.path("input").path("question").asText("问题"));
        ArrayNode pages = p.putArray("pages");
        // 若输入中包含已获准目录条目，默认选中首个可用专题页名。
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

    private String buildDefaultAssessCoverage(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode parts = root.putArray("parts");
        JsonNode input = payload.path("input");
        JsonNode inParts = input.path("parts");
        List<String> partIds = new ArrayList<>();
        if (inParts.isArray() && !inParts.isEmpty()) {
            for (JsonNode ip : inParts) {
                partIds.add(ip.path("id").asText("p1"));
            }
        } else {
            partIds.add("p1");
        }
        // 若输入中有可读专题事实则优先 SUPPORTED；否则若有已读增量则引用全部增量 SUPPORTED；否则 GAP。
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
                p.put("gap", "缺少支持该子问题的当前原文证据");
            }
        }
        return root.toString();
    }

    private String buildDefaultDreamAnalyze(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode notes = root.putArray("notes");
        JsonNode sources = extractRefsFromPayload(payload);
        if (!sources.isEmpty()) {
            ObjectNode n = notes.addObject();
            n.put("text", "汇总本批已核验事实");
            n.set("refs", sources);
        }
        return root.toString();
    }

    private String buildDefaultDreamOrganize(JsonNode payload) {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode pages = root.putArray("pages");
        JsonNode sources = extractRefsFromPayload(payload);
        if (!sources.isEmpty()) {
            ObjectNode page = pages.addObject();
            page.put("name", "schedule");
            page.put("title", "日程安排");
            page.put("description", "记录本受众已确认的日程与安排事实");
            ArrayNode facts = page.putArray("facts");
            ObjectNode f = facts.addObject();
            f.put("text", "已核验的日程安排汇总");
            f.set("refs", sources);
            page.putArray("links");
        }
        return root.toString();
    }

    private ArrayNode extractRefsFromPayload(JsonNode payload) {
        ArrayNode refs = MAPPER.createArrayNode();
        collectRecordRefs(payload.path("input"), refs);
        return refs;
    }

    private void collectRecordRefs(JsonNode node, ArrayNode out) {
        if (node == null || node.isNull()) {
            return;
        }
        if (node.isObject()) {
            if (node.has("record_id") && node.has("revision") && node.get("record_id").isTextual()) {
                String rid = node.get("record_id").asText();
                long rev = node.get("revision").asLong(1L);
                boolean dup = false;
                for (JsonNode existing : out) {
                    if (rid.equals(existing.path("record_id").asText()) && rev == existing.path("revision").asLong()) {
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
            node.fields().forEachRemaining(e -> collectRecordRefs(e.getValue(), out));
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectRecordRefs(child, out);
            }
        }
    }

    private String buildDefaultExecute(JsonNode payload) {
        JsonNode input = payload.path("input");
        JsonNode target = input.has("target") ? input.path("target") : input.path("focus");
        String eventId = target.has("eventId") ? target.path("eventId").asText() : target.path("id").asText("");
        ObjectNode out = MAPPER.createObjectNode();
        out.put("eventId", eventId);
        out.put("kind", "notify");
        out.put("index", 0);
        StringBuilder reply = new StringBuilder("已依据当前核验原文作答:");
        ArrayNode refs = out.putArray("source_refs");
        JsonNode evidence = input.path("evidence");
        if (evidence.isArray() && !evidence.isEmpty()) {
            for (JsonNode ev : evidence) {
                reply.append(' ').append(ev.path("text").asText(ev.path("content").asText("")));
                if (ev.has("ref")) {
                    refs.add(ev.get("ref"));
                } else if (ev.has("record_id")) {
                    ObjectNode r = refs.addObject();
                    r.put("record_id", ev.path("record_id").asText());
                    r.put("revision", ev.path("revision").asLong(1L));
                }
            }
        } else {
            reply.append(' ').append(target.path("text").asText(target.path("content").asText("ok")));
            ArrayNode extracted = extractRefsFromPayload(payload);
            extracted.forEach(refs::add);
        }
        out.put("value", reply.toString());
        out.put("checkpoint", "notified");
        return out.toString();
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

    /**
     * 检查请求的 {@code system} 或 {@code user} 消息中是否包含字面量 {@code json}（不区分大小写）。
     *
     * @param messages OpenAI 请求的 {@code messages} 数组
     * @return 包含返回 {@code true}，否则返回 {@code false}
     */
    static boolean containsJsonWordInSystemOrUser(JsonNode messages) {
        if (messages == null || !messages.isArray()) {
            return false;
        }
        for (JsonNode msg : messages) {
            String role = msg.path("role").asText("");
            if ("system".equals(role) || "user".equals(role)) {
                if (msg.path("content").asText("").toLowerCase(java.util.Locale.ROOT).contains("json")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void sendErrorResponse(HttpExchange exchange, int status, String errorBody) throws IOException {
        byte[] bytes = errorBody.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendJsonResponse(HttpExchange exchange, String assistantContent) throws IOException {
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("id", "chatcmpl-stage3a");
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
        chunk.put("id", "chatcmpl-stage3a-stream");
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
