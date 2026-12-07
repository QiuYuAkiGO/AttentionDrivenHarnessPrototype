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

/**
 * 模拟云端 OpenAI 兼容 Chat Completions 端点的回环桩，用于黑盒核验单推理槽、共享前缀、证据过滤与加急打断。
 */
final class Stage2MockCloudServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = AlphaProcessHarness.MAPPER;

    /**
     * 记录每次实际发往模型端点的 HTTP 请求快照。
     *
     * @param rawBody   原始请求 JSON 文本
     * @param body      解析后的请求 JSON 树
     * @param operation 后缀消息中的操作名（如 {@code score_batch} 或 {@code execute}）
     * @param prefix    不含末条后缀消息的共享前缀消息列表
     */
    record RecordedModelCall(String rawBody, JsonNode body, String operation, List<JsonNode> prefix) {}

    private final HttpServer server;
    private final List<RecordedModelCall> calls = new CopyOnWriteArrayList<>();
    private final AtomicInteger inFlight = new AtomicInteger(0);
    private final AtomicInteger maxConcurrent = new AtomicInteger(0);
    private final Map<String, Integer> scoreOverrides = new ConcurrentHashMap<>();
    private final Queue<String> scriptedScoreContents = new ConcurrentLinkedQueue<>();
    private volatile long responseDelayMs = 0L;
    private volatile int validMinutes = 10;
    private volatile CountDownLatch holdFirstExecuteLatch;
    private volatile CountDownLatch firstExecuteEnteredLatch;
    private final AtomicInteger executeCounter = new AtomicInteger(0);
    private final AtomicInteger scoreCounter = new AtomicInteger(0);
    private volatile int holdScoreCallNumber = -1;
    private volatile CountDownLatch scoreHeldEnteredLatch;
    private volatile CountDownLatch scoreHeldReleaseLatch;

    /**
     * 启动绑定到回环随机端口的模拟云端推理服务器。
     *
     * @throws IOException 端口绑定失败时抛出
     */
    Stage2MockCloudServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        this.server.setExecutor(Executors.newCachedThreadPool());
        this.server.createContext("/chat/completions", this::handleChatCompletions);
        this.server.start();
    }

    /**
     * 返回供 {@code ATTENTION_EXEC_URL} 使用的完整端点 URL。
     *
     * @return 回环 Chat Completions URL
     */
    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions";
    }

    /**
     * 为指定事件 ID（或包含子串）配置确定性评分分值。
     *
     * @param eventId 事件 ID
     * @param score   0–100 整数分值
     */
    void setScore(String eventId, int score) {
        scoreOverrides.put(eventId, score);
    }

    /**
     * 按先进先出顺序为后续 {@code score_batch} 调用（含同分支修复轮次）注入原始助手回复文本。
     *
     * @param rawAssistantContent 直接放入 {@code choices[0].message.content} 的原始字符串
     */
    void enqueueRawScoreResponse(String rawAssistantContent) {
        scriptedScoreContents.add(rawAssistantContent);
    }

    /**
     * 设置默认构造的评分响应中的 {@code validMinutes} 正整数有效期。
     *
     * @param minutes 有效分钟数
     */
    void setValidMinutes(int minutes) {
        this.validMinutes = minutes;
    }

    /**
     * 配置门栓以阻塞第 {@code callNumber} 次 {@code score_batch} 调用（从 1 开始计数），用于制造重启边界。
     *
     * @param callNumber   需要阻塞的评分调用序号
     * @param enteredLatch 进入该次调用时触发的门栓
     * @param releaseLatch 释放该次调用的门栓
     */
    void holdScoreCall(int callNumber, CountDownLatch enteredLatch, CountDownLatch releaseLatch) {
        this.holdScoreCallNumber = callNumber;
        this.scoreHeldEnteredLatch = enteredLatch;
        this.scoreHeldReleaseLatch = releaseLatch;
    }

    /**
     * 设置每次模型调用的固定响应延迟毫秒数，用于暴露并发违例。
     *
     * @param delayMs 延迟毫秒数
     */
    void setResponseDelayMs(long delayMs) {
        this.responseDelayMs = delayMs;
    }

    /**
     * 配置门栓以阻塞首次 {@code execute} 请求，便于在执行途中注入加急抢占。
     *
     * @param enteredLatch 进入首次 execute 时触发的门栓
     * @param releaseLatch 释放首次 execute 的门栓
     */
    void holdFirstExecute(CountDownLatch enteredLatch, CountDownLatch releaseLatch) {
        this.firstExecuteEnteredLatch = enteredLatch;
        this.holdFirstExecuteLatch = releaseLatch;
    }

    /**
     * 返回迄今记录的全部模型调用快照。
     *
     * @return 调用快照只读列表
     */
    List<RecordedModelCall> calls() {
        return List.copyOf(calls);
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
     * 处理一次 OpenAI 兼容 Chat Completions 请求并返回结构化评分或执行结果。
     *
     * @param exchange HTTP 交换上下文
     * @throws IOException 网络写入异常
     */
    private void handleChatCompletions(HttpExchange exchange) throws IOException {
        int current = inFlight.incrementAndGet();
        // 原子更新观测到的峰值在途请求数，用于验证全局单推理槽约束。
        maxConcurrent.accumulateAndGet(current, Math::max);
        try {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode body = MAPPER.readTree(raw);
            JsonNode messages = body.path("messages");
            int size = messages.size();
            List<JsonNode> prefix = size > 1
                    ? java.util.stream.IntStream.range(0, size - 1).mapToObj(messages::get).toList()
                    : List.of();
            JsonNode suffixPayload = findOperationPayload(messages);
            String operation = suffixPayload.path("operation").asText("unknown");
            calls.add(new RecordedModelCall(raw, body, operation, prefix));

            if (responseDelayMs > 0) {
                Thread.sleep(responseDelayMs);
            }
            if ("execute".equals(operation) && executeCounter.incrementAndGet() == 1 && holdFirstExecuteLatch != null) {
                if (firstExecuteEnteredLatch != null) {
                    firstExecuteEnteredLatch.countDown();
                }
                holdFirstExecuteLatch.await(10, TimeUnit.SECONDS);
            }

            String assistantContent;
            if ("score_batch".equals(operation)) {
                int sc = scoreCounter.incrementAndGet();
                if (sc == holdScoreCallNumber && scoreHeldReleaseLatch != null) {
                    if (scoreHeldEnteredLatch != null) {
                        scoreHeldEnteredLatch.countDown();
                    }
                    scoreHeldReleaseLatch.await(15, TimeUnit.SECONDS);
                }
                String scripted = scriptedScoreContents.poll();
                assistantContent = scripted != null ? scripted : buildScoreBatchContent(suffixPayload.path("input"));
            } else {
                assistantContent = buildExecuteContent(suffixPayload.path("input"));
            }
            boolean stream = body.path("stream").asBoolean(false);
            if (stream) {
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

    /**
     * 从消息序列末尾向前查找含 {@code operation} 的协议载荷，兼容同分支修复轮次末条为校验反馈的场景。
     *
     * @param messages 请求的 {@code messages} 数组
     * @return 解析后的 JSON 节点，未找到时返回空对象
     */
    private static JsonNode findOperationPayload(JsonNode messages) {
        if (messages == null || !messages.isArray()) {
            return MAPPER.createObjectNode();
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode parsed = parseSuffixPayload(messages.get(i));
            if (parsed.has("operation")) {
                return parsed;
            }
        }
        return MAPPER.createObjectNode();
    }

    /**
     * 从单条消息的 content 字段解析协议载荷 JSON。
     *
     * @param lastMessage 请求消息数组末项
     * @return 解析后的 JSON 节点，解析失败时返回空对象
     */
    private static JsonNode parseSuffixPayload(JsonNode lastMessage) {
        if (lastMessage == null) {
            return MAPPER.createObjectNode();
        }
        String content = lastMessage.path("content").asText("");
        try {
            return MAPPER.readTree(content);
        } catch (IOException ignored) {
            return MAPPER.createObjectNode();
        }
    }

    /**
     * 为 {@code score_batch} 中的每个候选构造符合契约的四维评分响应 JSON。
     *
     * @param input 评分后缀中的 {@code input} 节点
     * @return 助手返回的评分 JSON 文本
     * @throws IOException 序列化异常
     */
    private String buildScoreBatchContent(JsonNode input) throws IOException {
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode scores = root.putArray("scores");
        JsonNode candidates = input.has("candidates") ? input.path("candidates") : input.path("targets");
        if (candidates.isArray()) {
            for (JsonNode cand : candidates) {
                String id = cand.has("eventId") ? cand.path("eventId").asText() : cand.path("id").asText();
                int score = scoreOverrides.getOrDefault(id, 60);
                ObjectNode item = scores.addObject();
                item.put("eventId", id);
                item.put("id", id);
                item.put("baseImportance", score);
                item.put("baseUrgency", score);
                item.put("importanceRatePerMin", 0.0);
                item.put("urgencyRatePerMin", 0.0);
                item.put("validMinutes", validMinutes);
                item.put("rationale", "mock-cloud-score");
            }
        }
        return MAPPER.writeValueAsString(root);
    }

    /**
     * 为 {@code execute} 构造严格仅引用当前合格证据子集的执行响应 JSON。
     *
     * @param input 执行后缀中的 {@code input} 节点
     * @return 助手返回的执行 JSON 文本
     * @throws IOException 序列化异常
     */
    private static String buildExecuteContent(JsonNode input) throws IOException {
        JsonNode target = input.has("target") ? input.path("target") : input.path("focus");
        String eventId = target.has("eventId") ? target.path("eventId").asText() : target.path("id").asText("");
        JsonNode items = target.path("items");
        int nextIndex = target.path("committedCount").asInt(0);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("eventId", eventId);
        if (items.isArray() && items.size() > 0 && nextIndex < items.size()) {
            // 清单类型按契约产出 append 与连续 index 及原项文案。
            out.put("kind", "append");
            out.put("index", nextIndex);
            out.put("value", items.get(nextIndex).asText());
            out.put("checkpoint", "done-item-" + nextIndex);
        } else {
            out.put("kind", "notify");
            out.put("index", 0);
            StringBuilder reply = new StringBuilder("已处理:");
            ArrayNode cited = out.putArray("source_refs");
            JsonNode evidence = input.path("evidence");
            if (evidence.isArray() && evidence.size() > 0) {
                for (JsonNode ev : evidence) {
                    reply.append(' ').append(ev.path("text").asText(""));
                    if (ev.has("ref")) {
                        cited.add(ev.get("ref"));
                    }
                }
            } else {
                reply.append(' ').append(target.path("text").asText(target.path("content").asText("ok")));
            }
            out.put("value", reply.toString());
            out.put("checkpoint", "notified");
        }
        return MAPPER.writeValueAsString(out);
    }

    /**
     * 以非流式 OpenAI Chat Completions JSON 格式写回响应。
     *
     * @param exchange HTTP 交换上下文
     * @param content  助手文本内容
     * @throws IOException 写入异常
     */
    private static void sendJsonResponse(HttpExchange exchange, String content) throws IOException {
        ObjectNode resp = MAPPER.createObjectNode();
        ArrayNode choices = resp.putArray("choices");
        ObjectNode message = choices.addObject().putObject("message");
        message.put("role", "assistant");
        message.put("content", content);
        byte[] bytes = MAPPER.writeValueAsBytes(resp);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * 以 SSE 流式 OpenAI Chat Completions 格式写回响应。
     *
     * @param exchange HTTP 交换上下文
     * @param content  助手文本内容
     * @throws IOException 写入异常
     */
    private static void sendStreamResponse(HttpExchange exchange, String content) throws IOException {
        ObjectNode chunk = MAPPER.createObjectNode();
        chunk.putArray("choices").addObject().putObject("delta").put("content", content);
        String sse = "data: " + MAPPER.writeValueAsString(chunk) + "\n\ndata: [DONE]\n\n";
        byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * 停止回环模拟云端推理服务器。
     */
    @Override
    public void close() {
        server.stop(0);
    }
}
