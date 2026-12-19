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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 阶段 3B 专用回环 Memory v2 桩：完整支持 {@code /v2/candidates}、{@code /v2/receipts}、{@code /v2/read}
 * 及故障注入（响应丢失、409 冲突、回读字节篡改、持久化后挂起以制造窗口 2 崩溃恢复场景）。
 */
final class Stage3BMockMemoryV2Server implements AutoCloseable {

    private static final ObjectMapper MAPPER = AlphaProcessHarness.MAPPER;

    /**
     * 记录发往 Memory v2 的单次 HTTP 请求快照。
     *
     * @param method HTTP 方法
     * @param path   原始路径与查询串
     * @param auth   Authorization 请求头
     * @param body   解析后的 JSON 请求体
     */
    record RecordedHttp(String method, String path, String auth, JsonNode body) {}

    private static final class StoredRecord {
        final String recordId;
        final String sourceVenue;
        final String speaker;
        final String occurredAt;
        final String kind;
        final String basis;
        final String topic;
        long revision;
        String content;
        String status;
        List<Map.Entry<String, Long>> directSourceRefs;

        StoredRecord(
                String recordId,
                String sourceVenue,
                String speaker,
                String occurredAt,
                String kind,
                String basis,
                String topic,
                String content,
                List<Map.Entry<String, Long>> directSourceRefs) {
            this.recordId = recordId;
            this.sourceVenue = sourceVenue;
            this.speaker = speaker;
            this.occurredAt = occurredAt;
            this.kind = kind;
            this.basis = basis;
            this.topic = topic;
            this.revision = 1L;
            this.content = content;
            this.status = "ONLINE";
            this.directSourceRefs = directSourceRefs;
        }
    }

    private static final class StoredGrant {
        final String grantId;
        final String recordId;
        final long revision;
        final String targetConversationId;
        final String use;
        boolean active = true;

        StoredGrant(String grantId, String recordId, long revision, String targetConversationId, String use) {
            this.grantId = grantId;
            this.recordId = recordId;
            this.revision = revision;
            this.targetConversationId = targetConversationId;
            this.use = use;
        }
    }

    private record ChangeItem(long seq, String op, String recordId, long revision, String grantId) {}

    private final HttpServer server;
    private final ExecutorService handlers = Executors.newCachedThreadPool();
    private final String normalToken;
    private final String grantToken;
    private final String characterId;
    private final String streamId = UUID.randomUUID().toString();
    private final AtomicLong seqGen = new AtomicLong(0);

    private final Map<String, StoredRecord> records = new ConcurrentHashMap<>();
    private final Map<String, StoredGrant> grants = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> receiptsByKey = new ConcurrentHashMap<>();
    private final List<ChangeItem> changes = new CopyOnWriteArrayList<>();

    private final List<RecordedHttp> candidateRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> receiptRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> readRequests = new CopyOnWriteArrayList<>();

    private final AtomicBoolean dropNextCandidateResponseAfterDurable = new AtomicBoolean(false);
    private volatile boolean rejectAllCandidatesWith409;
    private final Map<String, String> tamperedReadbackByTopic = new ConcurrentHashMap<>();
    private volatile CountDownLatch holdAfterIndexCandidateDurableEntered;
    private volatile CountDownLatch holdAfterIndexCandidateDurableRelease;
    private volatile boolean enforceMaxReadLength16384;
    private volatile int shortReadMinStart = -1;
    private volatile int shortReadMaxCodepoints = Integer.MAX_VALUE;

    /**
     * 启动绑定到回环随机端口的阶段 3B 模拟 Memory v2 服务器。
     *
     * @param normalToken 普通服务凭据
     * @param grantToken  独立授权渠道凭据
     * @param characterId 绑定角色 ID
     * @throws IOException 端口绑定失败时抛出
     */
    Stage3BMockMemoryV2Server(String normalToken, String grantToken, String characterId) throws IOException {
        this.normalToken = normalToken;
        this.grantToken = grantToken;
        this.characterId = characterId;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        this.server.setExecutor(handlers);
        this.server.createContext("/v2/health", this::handleHealth);
        this.server.createContext("/v2/ingest", this::handleIngest);
        this.server.createContext("/v2/candidates", this::handleCandidates);
        this.server.createContext("/v2/receipts", this::handleReceipts);
        this.server.createContext("/v2/visibility-grants", this::handleVisibilityGrants);
        this.server.createContext("/v2/corrections", this::handleCorrections);
        this.server.createContext("/v2/read", this::handleRead);
        this.server.createContext("/v2/recall", this::handleRecall);
        this.server.createContext("/v2/changes", this::handleChanges);
        this.server.start();
    }

    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    String streamId() {
        return streamId;
    }

    /**
     * 注入一次候选响应丢失：服务端先持久落盘（使 {@code GET /v2/receipts} 可查到 DURABLE），随后返回 503。
     */
    void dropNextCandidateResponseAfterDurable() {
        dropNextCandidateResponseAfterDurable.set(true);
    }

    /**
     * 设置所有 {@code POST /v2/candidates} 返回 409 来源冲突。
     *
     * @param reject 是否返回 409
     */
    void setRejectAllCandidatesWith409(boolean reject) {
        this.rejectAllCandidatesWith409 = reject;
    }

    /**
     * 在双份回读（{@code POST /v2/read}）时对指定专题名返回被篡改的正文，以触发 B5 哈希/字节校验失败。
     *
     * @param topicName       专题页名（如 {@code ops-notes} 或 {@code _index}）
     * @param tamperedContent 篡改后的正文
     */
    void tamperReadbackForTopic(String topicName, String tamperedContent) {
        tamperedReadbackByTopic.put(topicName, tamperedContent);
    }

    /**
     * 当 {@code _index} 候选已持久落盘后、响应返回前挂起，便于外部强杀进程以构造 B6 中断窗口 2。
     *
     * @param entered 落盘后触发的门栓
     * @param release 释放门栓
     */
    void holdAfterIndexCandidateDurable(CountDownLatch entered, CountDownLatch release) {
        this.holdAfterIndexCandidateDurableEntered = entered;
        this.holdAfterIndexCandidateDurableRelease = release;
    }

    /**
     * 开启后严格按 0358280 OpenAPI 拒绝 {@code length < 1 || length > 16384} 的 {@code /v2/read} 请求。
     *
     * @param enforce 是否严格校验单窗长度上限
     */
    void setEnforceMaxReadLength16384(boolean enforce) {
        this.enforceMaxReadLength16384 = enforce;
    }

    /**
     * 当 {@code /v2/read} 请求的 {@code start >= minStart} 时，故意返回少于请求长度的截断正文以制造短读反例。
     *
     * @param minStart      触发短读的最小起始码点偏移
     * @param maxCodepoints 最多返回的码点数
     */
    void injectShortReadAfterStart(int minStart, int maxCodepoints) {
        this.shortReadMinStart = minStart;
        this.shortReadMaxCodepoints = maxCodepoints;
    }

    List<RecordedHttp> candidateRequests() {
        return List.copyOf(candidateRequests);
    }

    List<RecordedHttp> receiptRequests() {
        return List.copyOf(receiptRequests);
    }

    List<RecordedHttp> readRequests() {
        return List.copyOf(readRequests);
    }

    private void handleHealth(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("api_major", 2);
        resp.put("status", "TEXT_READY");
        resp.put("character_id", characterId);
        resp.put("stream_id", streamId);
        resp.put("retrieval_mode", "CELLS");
        resp.put("head_seq", seqGen.get());
        ArrayNode caps = resp.putArray("capabilities");
        MockMemoryV2Server.REQUIRED_CAPABILITIES.forEach(caps::add);
        sendJson(ex, 200, resp.toString());
    }

    private void handleIngest(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = readJson(ex);
        String sourceInstance = req.path("source_instance").asText("");
        String eventId = req.path("event_id").asText("");
        String key = sourceInstance + "\u0000" + eventId;
        ObjectNode existing = receiptsByKey.get(key);
        if (existing != null) {
            sendJson(ex, 200, existing.toString());
            return;
        }
        String conv = req.has("source_venue") ? req.path("source_venue").asText("")
                : req.path("context").path("conversation_id").asText("");
        String speaker = req.path("speaker").asText("");
        String occurredAt = req.path("occurred_at").asText("2026-12-07T08:00:00Z");
        String content = req.path("content").asText("");
        String recordId = MockMemoryV2Server.computeRecordId(sourceInstance, eventId);
        StoredRecord rec = new StoredRecord(recordId, conv, speaker, occurredAt,
                "observation", "direct", null, content, List.of(Map.entry(recordId, 1L)));
        records.put(recordId, rec);
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, "INGEST", recordId, 1L, null));

        ObjectNode receipt = MAPPER.createObjectNode();
        receipt.put("status", "DURABLE");
        receipt.put("stream_id", streamId);
        receipt.put("record_id", recordId);
        receipt.put("revision", 1L);
        receipt.put("seq", seq);
        receiptsByKey.put(key, receipt);
        sendJson(ex, 200, receipt.toString());
    }

    private void handleCandidates(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = readJson(ex);
        candidateRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), req));
        if (rejectAllCandidatesWith409) {
            sendJson(ex, 409, "{\"code\":\"CONFLICT\",\"message\":\"source revision conflict\"}");
            return;
        }
        String sourceInstance = req.path("source_instance").asText("");
        String eventId = req.path("event_id").asText("");
        String key = sourceInstance + "\u0000" + eventId;
        ObjectNode existing = receiptsByKey.get(key);
        if (existing != null) {
            sendJson(ex, 200, existing.toString());
            return;
        }
        String conv = req.path("context").path("conversation_id").asText("");
        String occurredAt = req.path("occurred_at").asText("2026-12-07T08:00:00Z");
        String topic = req.path("topic").asText("");
        String content = req.path("content").asText("");
        List<Map.Entry<String, Long>> srcRefs = new ArrayList<>();
        for (JsonNode sr : req.path("source_refs")) {
            srcRefs.add(Map.entry(sr.path("record_id").asText(""), sr.path("revision").asLong(1L)));
        }
        String recordId = MockMemoryV2Server.computeRecordId(sourceInstance, eventId);
        StoredRecord rec = new StoredRecord(recordId, conv, "MASTER", occurredAt,
                req.path("kind").asText("summary"), "inferred", topic, content, srcRefs);
        records.put(recordId, rec);
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, "CANDIDATE", recordId, 1L, null));

        ObjectNode receipt = MAPPER.createObjectNode();
        receipt.put("status", "DURABLE");
        receipt.put("stream_id", streamId);
        receipt.put("record_id", recordId);
        receipt.put("revision", 1L);
        receipt.put("seq", seq);
        receiptsByKey.put(key, receipt);

        if ("_index".equals(topic) && holdAfterIndexCandidateDurableEntered != null) {
            holdAfterIndexCandidateDurableEntered.countDown();
            try {
                if (holdAfterIndexCandidateDurableRelease != null) {
                    holdAfterIndexCandidateDurableRelease.await(12, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (dropNextCandidateResponseAfterDurable.compareAndSet(true, false)) {
            sendJson(ex, 503, "{\"code\":\"TRANSIENT_LOSS\"}");
            return;
        }
        sendJson(ex, 200, receipt.toString());
    }

    private void handleReceipts(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        receiptRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), MAPPER.createObjectNode()));
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        String key = q.getOrDefault("source_instance", "") + "\u0000" + q.getOrDefault("event_id", "");
        ObjectNode receipt = receiptsByKey.get(key);
        if (receipt == null) {
            sendJson(ex, 200, "{\"status\":\"NOT_FOUND\"}");
            return;
        }
        sendJson(ex, 200, receipt.toString());
    }

    private void handleVisibilityGrants(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, grantToken)) {
            return;
        }
        String path = ex.getRequestURI().getPath();
        JsonNode req = readJson(ex);
        if (path.endsWith("/revoke")) {
            String[] segs = path.split("/");
            String grantId = segs.length >= 4 ? segs[3] : "";
            StoredGrant g = grants.get(grantId);
            if (g != null) {
                g.active = false;
                long seq = seqGen.incrementAndGet();
                changes.add(new ChangeItem(seq, "REVOKE", g.recordId, g.revision, grantId));
                ObjectNode resp = MAPPER.createObjectNode();
                resp.put("status", "DURABLE");
                resp.put("record_id", g.recordId);
                resp.put("revision", g.revision);
                resp.put("grant_id", grantId);
                resp.put("seq", seq);
                sendJson(ex, 200, resp.toString());
                return;
            }
            sendJson(ex, 404, "{\"code\":\"NOT_FOUND\"}");
            return;
        }
        String grantId = sha256Hex(req.path("source_instance").asText("") + ":" + req.path("event_id").asText(""));
        String rid = req.path("source_ref").path("record_id").asText("");
        long rev = req.path("source_ref").path("revision").asLong(1L);
        String target = req.path("target_conversation_id").asText("");
        String use = req.path("use").asText("CITE");
        grants.put(grantId, new StoredGrant(grantId, rid, rev, target, use));
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, "GRANT", rid, rev, grantId));
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("status", "DURABLE");
        resp.put("record_id", rid);
        resp.put("revision", rev);
        resp.put("grant_id", grantId);
        resp.put("seq", seq);
        sendJson(ex, 200, resp.toString());
    }

    private void handleCorrections(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = readJson(ex);
        String rid = req.has("record_id") ? req.path("record_id").asText("") : req.path("source_ref").path("record_id").asText("");
        String op = req.path("operation").asText("REPLACE");
        StoredRecord rec = records.get(rid);
        if (rec == null) {
            sendJson(ex, 404, "{\"code\":\"NOT_FOUND\"}");
            return;
        }
        rec.revision += 1;
        if ("RETRACT".equals(op)) {
            rec.status = "RETRACTED";
        } else {
            rec.content = req.path("content").asText(rec.content);
        }
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, op, rid, rec.revision, null));
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("status", "DURABLE");
        resp.put("stream_id", streamId);
        resp.put("record_id", rid);
        resp.put("revision", rec.revision);
        resp.put("seq", seq);
        sendJson(ex, 200, resp.toString());
    }

    private void handleRead(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = readJson(ex);
        readRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), req));
        String targetConv = req.path("context").path("conversation_id").asText("");
        String use = req.path("use").asText("CITE");
        // 按 0358280 OpenAPI 优先读取顶层 start/length，兼容 window 对象。
        JsonNode window = req.path("window");
        int winStart = req.has("start") ? req.path("start").asInt(0)
                : (window.isObject() ? window.path("start").asInt(0) : 0);
        int winLen = req.has("length") ? req.path("length").asInt(16_384)
                : (window.isObject() ? window.path("length").asInt(16_384) : 16_384);
        if (enforceMaxReadLength16384 && (winLen < 1 || winLen > 16_384)) {
            sendJson(ex, 400, "{\"code\":\"INVALID_INPUT\",\"field\":\"length\"}");
            return;
        }
        int effectiveLen = (shortReadMinStart >= 0 && winStart >= shortReadMinStart)
                ? Math.min(winLen, shortReadMaxCodepoints)
                : winLen;

        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("stream_id", streamId);
        resp.put("read_seq", seqGen.get());
        ArrayNode items = resp.putArray("items");
        for (JsonNode t : req.path("targets")) {
            String rid = t.path("record_id").asText("");
            boolean hasRev = t.has("revision") && !t.get("revision").isNull();
            long wantRev = hasRev ? t.get("revision").asLong() : -1L;
            StoredRecord rec = records.get(rid);
            if (rec == null) {
                ObjectNode nf = items.addObject();
                nf.put("status", "NOT_FOUND");
                nf.put("record_id", rid);
                continue;
            }
            if (!isAuthorized(rec, targetConv, use)) {
                continue;
            }
            if (!"ONLINE".equals(rec.status)) {
                ObjectNode tomb = items.addObject();
                tomb.put("status", rec.status);
                ObjectNode ref = tomb.putObject("ref");
                ref.put("record_id", rec.recordId);
                ref.put("revision", rec.revision);
                continue;
            }
            if (hasRev && rec.revision != wantRev) {
                ObjectNode tomb = items.addObject();
                tomb.put("status", "SOURCE_CHANGED");
                ObjectNode ref = tomb.putObject("ref");
                ref.put("record_id", rec.recordId);
                ref.put("revision", rec.revision);
                continue;
            }
            String effectiveContent = (rec.topic != null && tamperedReadbackByTopic.containsKey(rec.topic))
                    ? tamperedReadbackByTopic.get(rec.topic)
                    : rec.content;
            ObjectNode item = items.addObject();
            ObjectNode ref = item.putObject("ref");
            ref.put("record_id", rec.recordId);
            ref.put("revision", rec.revision);
            ArrayNode srefs = item.putArray("source_refs");
            List<Map.Entry<String, Long>> leaves = expandLeaves(rec);
            if (leaves.isEmpty()) {
                srefs.add(ref.deepCopy());
            } else {
                for (Map.Entry<String, Long> leaf : leaves) {
                    ObjectNode sr = srefs.addObject();
                    sr.put("record_id", leaf.getKey());
                    sr.put("revision", leaf.getValue());
                }
            }
            item.put("status", "ONLINE");
            item.put("kind", rec.kind);
            item.put("basis", rec.basis);
            item.put("view", "L1");
            item.put("text", sliceByCodepoints(effectiveContent, winStart, effectiveLen));
            item.put("occurred_at", rec.occurredAt);
            item.put("speaker", rec.speaker);
            item.put("source_venue", rec.sourceVenue);
            if (rec.topic != null && !rec.topic.isBlank()) {
                item.put("topic", rec.topic);
            }
            item.put("assertion_active", true);
            item.put("evidence_active", true);
            if ("READ".equals(use)) {
                item.put("use", "READ");
            } else {
                item.put("citation_scope", targetConv);
            }
        }
        sendJson(ex, 200, resp.toString());
    }

    /**
     * 为合流后的 3A 缺口检索提供最小合规 {@code POST /v2/recall} 响应。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 读写异常
     */
    private void handleRecall(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = readJson(ex);
        String targetConv = req.path("context").path("conversation_id").asText("");
        String use = req.path("use").asText("CITE");
        int limit = req.path("limit").asInt(5);
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("stream_id", streamId);
        resp.put("read_seq", seqGen.get());
        ArrayNode items = resp.putArray("items");
        int count = 0;
        for (StoredRecord rec : records.values()) {
            if (count >= limit) {
                break;
            }
            if (!"ONLINE".equals(rec.status) || !"observation".equals(rec.kind)) {
                continue;
            }
            if (!isAuthorized(rec, targetConv, use)) {
                continue;
            }
            ObjectNode item = items.addObject();
            ObjectNode ref = item.putObject("ref");
            ref.put("record_id", rec.recordId);
            ref.put("revision", rec.revision);
            item.putArray("source_refs").add(ref.deepCopy());
            item.put("status", "ONLINE");
            item.put("kind", rec.kind);
            item.put("basis", rec.basis);
            item.put("view", "L1");
            item.put("text", rec.content);
            item.put("occurred_at", rec.occurredAt);
            item.put("speaker", rec.speaker);
            item.put("source_venue", rec.sourceVenue);
            item.put("assertion_active", true);
            item.put("evidence_active", true);
            if ("READ".equals(use)) {
                item.put("use", "READ");
            } else {
                item.put("citation_scope", targetConv);
            }
            count++;
        }
        ObjectNode assessment = resp.putObject("assessment");
        assessment.put("state", items.isEmpty() ? "NOT_FOUND" : "DIRECT");
        assessment.put("sufficient", !items.isEmpty());
        assessment.put("absence_confirmed", false);
        sendJson(ex, 200, resp.toString());
    }

    private void handleChanges(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        Map<String, String> q = parseQuery(ex.getRequestURI().getRawQuery());
        long after = Long.parseLong(q.getOrDefault("after", q.getOrDefault("after_seq", "0")));
        long through = seqGen.get();
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("stream_id", streamId);
        resp.put("through", through);
        long nextAfter = after;
        ArrayNode items = resp.putArray("items");
        for (ChangeItem c : changes) {
            if (c.seq() > after && c.seq() <= through) {
                ObjectNode it = items.addObject();
                it.put("seq", c.seq());
                it.put("op", c.op());
                it.put("record_id", c.recordId());
                it.put("revision", c.revision());
                if (c.grantId() != null) {
                    it.put("grant_id", c.grantId());
                }
                nextAfter = c.seq();
            }
        }
        resp.put("next_after", nextAfter);
        sendJson(ex, 200, resp.toString());
    }

    private boolean isAuthorized(StoredRecord rec, String targetConv, String use) {
        if (targetConv.equals(rec.sourceVenue)) {
            return true;
        }
        for (StoredGrant g : grants.values()) {
            if (g.active && g.recordId.equals(rec.recordId) && g.revision == rec.revision
                    && g.targetConversationId.equals(targetConv)) {
                if ("READ".equals(use) || "CITE".equals(g.use)) {
                    return true;
                }
            }
        }
        return false;
    }

    private List<Map.Entry<String, Long>> expandLeaves(StoredRecord rec) {
        if ("direct".equals(rec.basis)) {
            return List.of(Map.entry(rec.recordId, rec.revision));
        }
        List<Map.Entry<String, Long>> leaves = new ArrayList<>();
        for (Map.Entry<String, Long> ref : rec.directSourceRefs) {
            StoredRecord child = records.get(ref.getKey());
            if (child == null || "direct".equals(child.basis)) {
                leaves.add(ref);
            } else {
                leaves.addAll(expandLeaves(child));
            }
        }
        return leaves;
    }

    private static String sliceByCodepoints(String text, int start, int length) {
        int total = text.codePointCount(0, text.length());
        if (start >= total || length <= 0) {
            return "";
        }
        int endCp = Math.min(total, start + length);
        int startIdx = text.offsetByCodePoints(0, start);
        int endIdx = text.offsetByCodePoints(0, endCp);
        return text.substring(startIdx, endIdx);
    }

    private boolean requireAuth(HttpExchange ex, String expectedToken) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + expectedToken).equals(auth)) {
            sendJson(ex, 401, "{\"code\":\"UNAUTHORIZED\"}");
            return false;
        }
        return true;
    }

    private static JsonNode readJson(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return raw.isBlank() ? MAPPER.createObjectNode() : MAPPER.readTree(raw);
    }

    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return out;
        }
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
                String v = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(k, v);
            }
        }
        return out;
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        server.stop(0);
        handlers.shutdownNow();
    }
}
