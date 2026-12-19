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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * 面向 {@code alpha-tools/1} 协议的回环模拟云模型服务端（OpenAI Chat Completions 兼容）。
 *
 * <p>用于独立黑盒测试：通过 {@code provider=cloud} 正式 EXEC 端点捕获 Alpha 发出的每一次
 * 原生工具调用请求（{@code tools}、{@code tool_choice}、{@code parallel_tool_calls}、
 * {@code messages} 等），并按分支路由返回预设的单工具调用、非法外壳或 HTTP 故障。
 */
final class AlphaMcpMockCloudServer implements AutoCloseable {

    private static final ObjectMapper MAPPER = AlphaProcessHarness.MAPPER;

    /**
     * 单次捕获到的模型 HTTP 请求记录。
     *
     * @param index      从 1 开始的全局请求序号
     * @param path       请求路径
     * @param branch     由工具列表推断出的逻辑分支名
     * @param toolNames  本轮请求声明的工具名集合（保持原序）
     * @param rawBody    原始 UTF-8 请求体
     * @param body       解析后的 JSON 请求体
     */
    record CapturedRequest(
            int index,
            String path,
            String branch,
            List<String> toolNames,
            String rawBody,
            JsonNode body) {

        /**
         * 返回首个 {@code role="system"} 消息的正文文本，不存在时返回空串。
         *
         * @return system 提示词全文
         */
        String systemPrompt() {
            JsonNode messages = body.path("messages");
            if (messages.isArray()) {
                for (JsonNode msg : messages) {
                    if ("system".equals(msg.path("role").asText())) {
                        return msg.path("content").asText("");
                    }
                }
            }
            return "";
        }

        /**
         * 返回首条 {@code role="user"} 消息的正文文本，不存在时返回空串。
         *
         * @return 首条 user 载荷原文
         */
        String firstUserContent() {
            JsonNode messages = body.path("messages");
            if (messages.isArray()) {
                for (JsonNode msg : messages) {
                    if ("user".equals(msg.path("role").asText())) {
                        return msg.path("content").asText("");
                    }
                }
            }
            return "";
        }

        /**
         * 返回最后一条消息的 JSON 节点，用于核对纠错诊断或工具回包。
         *
         * @return 末条消息节点，缺失时返回缺失节点
         */
        JsonNode lastMessage() {
            JsonNode messages = body.path("messages");
            if (messages.isArray() && !messages.isEmpty()) {
                return messages.get(messages.size() - 1);
            }
            return MAPPER.missingNode();
        }
    }

    /**
     * 预设的模型 HTTP 响应定义。
     *
     * @param status      HTTP 状态码
     * @param contentType 响应 Content-Type
     * @param body        响应正文
     * @param delayMs     发送响应前的可选人为延迟（毫秒）
     */
    record ScriptedResponse(int status, String contentType, String body, long delayMs) {
    }

    private final HttpServer server;
    private final ExecutorService handlers = Executors.newCachedThreadPool();
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private final Map<String, Queue<Function<CapturedRequest, ScriptedResponse>>> branchQueues =
            new ConcurrentHashMap<>();
    private final Queue<Function<CapturedRequest, ScriptedResponse>> defaultQueue = new ConcurrentLinkedQueue<>();
    private final Map<String, Function<CapturedRequest, ScriptedResponse>> branchFallbacks =
            new ConcurrentHashMap<>();
    private final AtomicInteger seq = new AtomicInteger(0);
    private final AtomicInteger callIdSeq = new AtomicInteger(0);
    private final AtomicReference<AssertionError> handlerFailure = new AtomicReference<>();

    /**
     * 启动绑定在回环地址随机端口的模拟云模型服务端。
     *
     * @throws IOException 端口绑定失败时抛出
     */
    AlphaMcpMockCloudServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setExecutor(handlers);
        this.server.createContext("/v1/chat/completions", this::handleChat);
        this.server.createContext("/chat/completions", this::handleChat);
        this.server.start();
        // 默认后台归纳兜底：避免前台用例因未显式编排后台归纳队列而卡住，仍可在专项测试中覆写。
        setBranchFallback("background_analysis", req -> toolCallResponse(
                nextCallId(), "submit_analysis", Map.of("kind", "QUESTION", "fact_spans", List.of())));
    }

    /**
     * 返回本回环服务的 Chat Completions 完整 URL。
     *
     * @return 回环 HTTP URL
     */
    String chatUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/chat/completions";
    }

    /**
     * 向指定分支队列追加一个按请求动态生成响应的处理器。
     *
     * @param branch  分支标识（如 {@code foreground}、{@code background_analysis}、
     *                {@code background_dream_analyze}、{@code background_dream_organize}）
     * @param handler 响应构造回调
     */
    void enqueueForBranch(String branch, Function<CapturedRequest, ScriptedResponse> handler) {
        branchQueues.computeIfAbsent(branch, k -> new ConcurrentLinkedQueue<>()).add(handler);
    }

    /**
     * 向指定分支队列追加一个固定响应。
     *
     * @param branch   分支标识
     * @param response 预设响应
     */
    void enqueueForBranch(String branch, ScriptedResponse response) {
        enqueueForBranch(branch, req -> response);
    }

    /**
     * 向默认前台队列追加固定响应。
     *
     * @param response 预设响应
     */
    void enqueueForeground(ScriptedResponse response) {
        enqueueForBranch("foreground", response);
    }

    /**
     * 向默认前台队列追加动态响应处理器。
     *
     * @param handler 响应构造回调
     */
    void enqueueForeground(Function<CapturedRequest, ScriptedResponse> handler) {
        enqueueForBranch("foreground", handler);
    }

    /**
     * 设置指定分支队列耗尽时的兜底响应生成器；传入 {@code null} 可清除兜底。
     *
     * @param branch  分支标识
     * @param handler 兜底回调，为 {@code null} 时移除
     */
    void setBranchFallback(String branch, Function<CapturedRequest, ScriptedResponse> handler) {
        if (handler == null) {
            branchFallbacks.remove(branch);
        } else {
            branchFallbacks.put(branch, handler);
        }
    }

    /**
     * 返回截至目前捕获到的全部模型请求快照。
     *
     * @return 按到达顺序排列的请求列表
     */
    List<CapturedRequest> requests() {
        return List.copyOf(captured);
    }

    /**
     * 返回指定分支捕获到的全部模型请求快照。
     *
     * @param branch 分支标识
     * @return 匹配分支的请求列表
     */
    List<CapturedRequest> requestsForBranch(String branch) {
        List<CapturedRequest> out = new ArrayList<>();
        for (CapturedRequest req : captured) {
            if (branch.equals(req.branch())) {
                out.add(req);
            }
        }
        return out;
    }

    /**
     * 生成本测试服务内唯一的模拟 {@code tool_call_id}。
     *
     * @return 唯一工具调用 ID
     */
    String nextCallId() {
        return "call_test_" + callIdSeq.incrementAndGet();
    }

    /**
     * 构造符合 {@code 03-model.md} §2.2 的合法单工具调用非流式响应。
     *
     * @param callId    工具调用 ID
     * @param toolName  工具名称
     * @param arguments 可序列化为 JSON 对象的参数映射
     * @return HTTP 200 Chat Completions 响应
     */
    static ScriptedResponse toolCallResponse(String callId, String toolName, Object arguments) {
        try {
            String argsJson = MAPPER.writeValueAsString(arguments);
            return toolCallRawArgumentsResponse(callId, toolName, argsJson, null, 0L);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 构造带原始参数字符串、可选额外正文与延迟的单工具调用响应（可用于正反例）。
     *
     * @param callId       工具调用 ID
     * @param toolName     工具名称
     * @param rawArguments 原始 {@code function.arguments} 字符串
     * @param content      assistant.content（合法时应为 {@code null} 或空串）
     * @param delayMs      响应前人为延迟毫秒数
     * @return HTTP 200 Chat Completions 响应
     */
    static ScriptedResponse toolCallRawArgumentsResponse(
            String callId, String toolName, String rawArguments, String content, long delayMs) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", "chatcmpl-" + callId);
        root.put("object", "chat.completion");
        root.put("model", "alpha-test-model");
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        choice.put("finish_reason", "tool_calls");
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        if (content == null) {
            message.putNull("content");
        } else {
            message.put("content", content);
        }
        ArrayNode calls = message.putArray("tool_calls");
        ObjectNode call = calls.addObject();
        call.put("id", callId);
        call.put("type", "function");
        ObjectNode fn = call.putObject("function");
        fn.put("name", toolName);
        fn.put("arguments", rawArguments);
        ObjectNode usage = root.putObject("usage");
        usage.put("prompt_tokens", 100);
        usage.put("completion_tokens", 20);
        usage.put("total_tokens", 120);
        return new ScriptedResponse(200, "application/json", root.toString(), delayMs);
    }

    /**
     * 构造非法纯文本（无 {@code tool_calls}）的 assistant 响应，用于反例测试。
     *
     * @param text 自由文本正文
     * @return HTTP 200 响应
     */
    static ScriptedResponse plainTextResponse(String text) {
        ObjectNode root = MAPPER.createObjectNode();
        root.put("id", "chatcmpl-plain");
        root.put("object", "chat.completion");
        root.put("model", "alpha-test-model");
        ArrayNode choices = root.putArray("choices");
        ObjectNode choice = choices.addObject();
        choice.put("index", 0);
        choice.put("finish_reason", "stop");
        ObjectNode message = choice.putObject("message");
        message.put("role", "assistant");
        message.put("content", text);
        return new ScriptedResponse(200, "application/json", root.toString(), 0L);
    }

    /**
     * 构造非法并行双工具调用响应，用于验证驱动拒绝多调用。
     *
     * @param firstId    第一个调用 ID
     * @param firstName  第一个工具名
     * @param firstArgs  第一个工具参数
     * @param secondId   第二个调用 ID
     * @param secondName 第二个工具名
     * @param secondArgs 第二个工具参数
     * @return HTTP 200 响应
     */
    static ScriptedResponse parallelToolCallsResponse(
            String firstId, String firstName, Object firstArgs,
            String secondId, String secondName, Object secondArgs) {
        try {
            ObjectNode root = MAPPER.createObjectNode();
            root.put("id", "chatcmpl-parallel");
            root.put("object", "chat.completion");
            root.put("model", "alpha-test-model");
            ArrayNode choices = root.putArray("choices");
            ObjectNode choice = choices.addObject();
            choice.put("index", 0);
            choice.put("finish_reason", "tool_calls");
            ObjectNode message = choice.putObject("message");
            message.put("role", "assistant");
            message.putNull("content");
            ArrayNode calls = message.putArray("tool_calls");
            addCall(calls, firstId, firstName, MAPPER.writeValueAsString(firstArgs));
            addCall(calls, secondId, secondName, MAPPER.writeValueAsString(secondArgs));
            return new ScriptedResponse(200, "application/json", root.toString(), 0L);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 构造指定状态码的 HTTP 错误响应（如 401/402/500）。
     *
     * @param status  HTTP 状态码
     * @param message 错误说明
     * @return 错误响应
     */
    static ScriptedResponse httpErrorResponse(int status, String message) {
        ObjectNode root = MAPPER.createObjectNode();
        ObjectNode err = root.putObject("error");
        err.put("message", message);
        err.put("type", "api_error");
        return new ScriptedResponse(status, "application/json", root.toString(), 0L);
    }

    private static void addCall(ArrayNode calls, String id, String name, String argsJson) {
        ObjectNode call = calls.addObject();
        call.put("id", id);
        call.put("type", "function");
        ObjectNode fn = call.putObject("function");
        fn.put("name", name);
        fn.put("arguments", argsJson);
    }

    /**
     * 根据请求声明的工具白名单推断逻辑分支，便于前台与后台异步调用互不干扰。
     *
     * @param toolNames 本次请求声明的工具名列表
     * @return 逻辑分支名
     */
    private static String inferBranch(List<String> toolNames) {
        Set<String> set = new LinkedHashSet<>(toolNames);
        if (set.contains("submit_analysis")) {
            return "background_analysis";
        }
        if (set.contains("submit_notes")) {
            return "background_dream_analyze";
        }
        if (set.contains("submit_pages")) {
            return "background_dream_organize";
        }
        if (set.contains("append_current")) {
            return "foreground";
        }
        if (!set.isEmpty()) {
            return "foreground";
        }
        return "legacy_or_unknown";
    }

    private void handleChat(HttpExchange exchange) throws IOException {
        try {
            byte[] rawBytes = exchange.getRequestBody().readAllBytes();
            String rawBody = new String(rawBytes, StandardCharsets.UTF_8);
            JsonNode body = MAPPER.readTree(rawBody);
            List<String> toolNames = new ArrayList<>();
            JsonNode tools = body.path("tools");
            if (tools.isArray()) {
                for (JsonNode t : tools) {
                    String name = t.path("function").path("name").asText("");
                    if (!name.isEmpty()) {
                        toolNames.add(name);
                    }
                }
            }
            String branch = inferBranch(toolNames);
            CapturedRequest req = new CapturedRequest(
                    seq.incrementAndGet(),
                    exchange.getRequestURI().getPath(),
                    branch,
                    List.copyOf(toolNames),
                    rawBody,
                    body);
            captured.add(req);

            Function<CapturedRequest, ScriptedResponse> handler = null;
            Queue<Function<CapturedRequest, ScriptedResponse>> q = branchQueues.get(branch);
            if (q != null) {
                handler = q.poll();
            }
            if (handler == null) {
                handler = defaultQueue.poll();
            }
            if (handler == null) {
                handler = branchFallbacks.get(branch);
            }
            ScriptedResponse resp;
            try {
                resp = handler != null
                        ? handler.apply(req)
                        : httpErrorResponse(500, "No scripted response for branch=" + branch + " tools=" + toolNames);
            } catch (AssertionError failure) {
                // HTTP 回调在线程池运行。即使客户端自动重试成功，测试也必须报告原断言。
                handlerFailure.compareAndSet(null, failure);
                resp = httpErrorResponse(500, "Mock handler assertion failed");
            }

            if (resp.delayMs() > 0) {
                try {
                    Thread.sleep(resp.delayMs());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] out = resp.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", resp.contentType());
            exchange.sendResponseHeaders(resp.status(), out.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(out);
            }
        } catch (Exception e) {
            byte[] err = ("{\"error\":{\"message\":\"" + e.getMessage() + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(500, err.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(err);
            }
        }
    }

    @Override
    public void close() {
        server.stop(0);
        handlers.shutdownNow();
        if (handlerFailure.get() != null) throw handlerFailure.get();
    }
}
