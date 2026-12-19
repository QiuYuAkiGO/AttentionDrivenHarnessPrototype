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
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 严格遵循固定版 Memory v2 OpenAPI（/v2/health、/v2/ingest、/v2/receipts）的回环 HTTP 测试桩。
 *
 * <p>仅用于黑盒验证 Alpha 进程从约定 HTTP 边界发出的请求及对各类契约响应/故障的处理语义。
 */
final class MockMemoryV2Server implements AutoCloseable {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final List<String> REQUIRED_CAPABILITIES = List.of(
            "durable_ingest", "read_refs", "audience_reads", "author_grants");

    record RecordedHealth(String authorizationHeader) {}

    record RecordedIngest(
            String authorizationHeader,
            String rawBody,
            JsonNode body,
            String sourceInstance,
            String eventId) {}

    record RecordedReceiptLookup(
            String authorizationHeader,
            String rawQuery,
            String sourceInstance,
            String eventId) {}

    record StoredReceipt(String recordId, long revision, long seq, JsonNode frozenBody) {}

    sealed interface IngestAction permits IngestAction.Normal, IngestAction.PersistThenDrop, IngestAction.HttpError {
        record Normal() implements IngestAction {}
        record PersistThenDrop() implements IngestAction {}
        record HttpError(int status, String jsonBody) implements IngestAction {}
    }

    sealed interface ReceiptAction permits ReceiptAction.Normal, ReceiptAction.HttpError {
        record Normal() implements ReceiptAction {}
        record HttpError(int status, String jsonBody) implements ReceiptAction {}
    }

    private final HttpServer server;
    private final ExecutorService handlers = Executors.newCachedThreadPool();
    private final String expectedBearerToken;
    private final AtomicLong seqGenerator = new AtomicLong(0);

    private volatile int healthHttpStatus = 200;
    private volatile int apiMajor = 2;
    private volatile String healthStatus = "TEXT_READY";
    private volatile String characterId;
    private volatile String streamId;
    private volatile List<String> capabilities = new ArrayList<>(REQUIRED_CAPABILITIES);

    private final List<RecordedHealth> healthRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedIngest> ingestRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedReceiptLookup> receiptRequests = new CopyOnWriteArrayList<>();
    private final List<String> httpTimeline = new CopyOnWriteArrayList<>();

    private final Map<String, StoredReceipt> durableStore = new ConcurrentHashMap<>();
    private final Map<String, Queue<IngestAction>> ingestActionQueues = new ConcurrentHashMap<>();
    private final Map<String, ReceiptAction> receiptActionOverrides = new ConcurrentHashMap<>();
    private volatile ReceiptAction defaultReceiptAction = new ReceiptAction.Normal();

    MockMemoryV2Server(String expectedBearerToken, String characterId, String streamId) throws IOException {
        this.expectedBearerToken = expectedBearerToken;
        this.characterId = characterId;
        this.streamId = streamId;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.setExecutor(handlers);
        this.server.createContext("/v2/health", this::handleHealth);
        this.server.createContext("/v2/ingest", this::handleIngest);
        this.server.createContext("/v2/receipts", this::handleReceipts);
        this.server.start();
    }

    static MockMemoryV2Server startDefault(String token, String characterId) throws IOException {
        return new MockMemoryV2Server(token, characterId, UUID.randomUUID().toString());
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    String streamId() {
        return streamId;
    }

    void setStreamId(String streamId) {
        this.streamId = streamId;
    }

    void setCharacterId(String characterId) {
        this.characterId = characterId;
    }

    void setCapabilities(List<String> capabilities) {
        this.capabilities = List.copyOf(capabilities);
    }

    void setHealthHttpStatus(int status) {
        this.healthHttpStatus = status;
    }

    void enqueueIngestAction(String eventId, IngestAction action) {
        ingestActionQueues.compute(eventId, (k, q) -> {
            Queue<IngestAction> queue = (q == null) ? new ArrayDeque<>() : q;
            queue.add(action);
            return queue;
        });
    }

    void setReceiptAction(String eventId, ReceiptAction action) {
        if (action == null) {
            receiptActionOverrides.remove(eventId);
        } else {
            receiptActionOverrides.put(eventId, action);
        }
    }

    void setDefaultReceiptAction(ReceiptAction action) {
        this.defaultReceiptAction = action;
    }

    List<RecordedHealth> healthRequests() {
        return List.copyOf(healthRequests);
    }

    List<RecordedIngest> ingestRequests() {
        return List.copyOf(ingestRequests);
    }

    List<RecordedIngest> ingestRequestsFor(String eventId) {
        return ingestRequests.stream().filter(r -> eventId.equals(r.eventId())).toList();
    }

    List<RecordedReceiptLookup> receiptRequests() {
        return List.copyOf(receiptRequests);
    }

    List<RecordedReceiptLookup> receiptRequestsFor(String eventId) {
        return receiptRequests.stream().filter(r -> eventId.equals(r.eventId())).toList();
    }

    List<String> httpTimeline() {
        return List.copyOf(httpTimeline);
    }

    void clearRequestLogs() {
        healthRequests.clear();
        ingestRequests.clear();
        receiptRequests.clear();
        httpTimeline.clear();
    }

    StoredReceipt storedReceipt(String sourceInstance, String eventId) {
        return durableStore.get(storeKey(sourceInstance, eventId));
    }

    /**
     * 按契约第 4 节计算稳定事件 ID：{@code msg:} + SHA-256(conversationId + '\n' + messageId)。
     */
    static String computeEventId(String conversationId, String messageId) {
        byte[] input = (conversationId + "\n" + messageId).getBytes(StandardCharsets.UTF_8);
        return "msg:" + sha256Hex(input);
    }

    /**
     * 按契约第 5 节与 Memory v2 规则计算原文记录 ID：紧凑 JSON 数组 {@code [source_instance,event_id]} 的 SHA-256。
     */
    static String computeRecordId(String sourceInstance, String eventId) {
        try {
            String compactArray = MAPPER.writeValueAsString(List.of(sourceInstance, eventId));
            return sha256Hex(compactArray.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String storeKey(String sourceInstance, String eventId) {
        return sourceInstance + "\u0000" + eventId;
    }

    private boolean verifyAuth(HttpExchange exchange) throws IOException {
        String auth = exchange.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + expectedBearerToken).equals(auth)) {
            sendJson(exchange, 401, "{\"code\":\"UNAUTHENTICATED\"}");
            return false;
        }
        return true;
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"code\":\"METHOD_NOT_ALLOWED\"}");
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            healthRequests.add(new RecordedHealth(auth));
            if (!verifyAuth(exchange)) {
                return;
            }
            if (healthHttpStatus != 200) {
                sendJson(exchange, healthHttpStatus, "{\"code\":\"STORAGE_UNAVAILABLE\"}");
                return;
            }
            ObjectNode body = MAPPER.createObjectNode();
            body.put("api_major", apiMajor);
            body.put("status", healthStatus);
            body.put("character_id", characterId);
            body.put("stream_id", streamId);
            body.put("head_seq", seqGenerator.get());
            ArrayNode caps = body.putArray("capabilities");
            for (String cap : capabilities) {
                caps.add(cap);
            }
            sendJson(exchange, 200, MAPPER.writeValueAsString(body));
        } finally {
            exchange.close();
        }
    }

    private void handleIngest(HttpExchange exchange) throws IOException {
        try {
            if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"code\":\"METHOD_NOT_ALLOWED\"}");
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!verifyAuth(exchange)) {
                return;
            }
            String rawBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode json = MAPPER.readTree(rawBody);
            String sourceInstance = json.path("source_instance").asText("");
            String eventId = json.path("event_id").asText("");
            ingestRequests.add(new RecordedIngest(auth, rawBody, json, sourceInstance, eventId));
            httpTimeline.add("POST /v2/ingest " + eventId);

            IngestAction action = pollIngestAction(eventId);
            if (action instanceof IngestAction.HttpError err) {
                sendJson(exchange, err.status(), err.jsonBody());
                return;
            }
            if (action instanceof IngestAction.PersistThenDrop) {
                persistOrGetReceipt(sourceInstance, eventId, json);
                // 刻意不写响应头直接关闭连接，模拟写入落盘后断连/丢回执。
                exchange.close();
                return;
            }

            String key = storeKey(sourceInstance, eventId);
            StoredReceipt existing = durableStore.get(key);
            if (existing != null && !existing.frozenBody().equals(json)) {
                sendJson(exchange, 409, "{\"code\":\"EVENT_ID_CONTENT_CONFLICT\"}");
                return;
            }
            StoredReceipt receipt = persistOrGetReceipt(sourceInstance, eventId, json);
            sendJson(exchange, 200, receiptJson(receipt));
        } finally {
            exchange.close();
        }
    }

    private void handleReceipts(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
                sendJson(exchange, 405, "{\"code\":\"METHOD_NOT_ALLOWED\"}");
                return;
            }
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            if (!verifyAuth(exchange)) {
                return;
            }
            String rawQuery = exchange.getRequestURI().getRawQuery();
            Map<String, String> params = parseQuery(rawQuery);
            String sourceInstance = params.getOrDefault("source_instance", "");
            String eventId = params.getOrDefault("event_id", "");
            receiptRequests.add(new RecordedReceiptLookup(auth, rawQuery, sourceInstance, eventId));

            ReceiptAction action = receiptActionOverrides.getOrDefault(eventId, defaultReceiptAction);
            if (action instanceof ReceiptAction.HttpError err) {
                httpTimeline.add("GET /v2/receipts " + eventId + " -> " + err.status());
                sendJson(exchange, err.status(), err.jsonBody());
                return;
            }
            StoredReceipt receipt = durableStore.get(storeKey(sourceInstance, eventId));
            if (receipt == null) {
                httpTimeline.add("GET /v2/receipts " + eventId + " -> 200 NOT_FOUND");
                sendJson(exchange, 200, "{\"status\":\"NOT_FOUND\"}");
            } else {
                httpTimeline.add("GET /v2/receipts " + eventId + " -> 200 DURABLE");
                sendJson(exchange, 200, receiptJson(receipt));
            }
        } finally {
            exchange.close();
        }
    }

    private IngestAction pollIngestAction(String eventId) {
        Queue<IngestAction> queue = ingestActionQueues.get(eventId);
        if (queue == null) {
            return new IngestAction.Normal();
        }
        synchronized (queue) {
            IngestAction next = queue.poll();
            return next != null ? next : new IngestAction.Normal();
        }
    }

    private StoredReceipt persistOrGetReceipt(String sourceInstance, String eventId, JsonNode body) {
        return durableStore.computeIfAbsent(storeKey(sourceInstance, eventId), k -> new StoredReceipt(
                computeRecordId(sourceInstance, eventId),
                1L,
                seqGenerator.incrementAndGet(),
                body));
    }

    private static String receiptJson(StoredReceipt receipt) throws IOException {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("status", "DURABLE");
        node.put("record_id", receipt.recordId());
        node.put("revision", receipt.revision());
        node.put("seq", receipt.seq());
        return MAPPER.writeValueAsString(node);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) {
            return params;
        }
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                params.put(key, val);
            }
        }
        return params;
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        handlers.shutdownNow();
    }
}
