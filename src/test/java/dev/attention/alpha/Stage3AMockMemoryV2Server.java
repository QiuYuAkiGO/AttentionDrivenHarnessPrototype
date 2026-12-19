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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 阶段 3A 专用回环 Memory v2 桩：完整支持 {@code /v2/health}、{@code /v2/ingest}、{@code /v2/read}、
 * {@code /v2/recall}、{@code /v2/cards}、{@code /v2/candidates}、{@code /v2/receipts}、
 * {@code /v2/visibility-grants}、{@code /v2/corrections} 与 {@code /v2/changes}。
 */
final class Stage3AMockMemoryV2Server implements AutoCloseable {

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

    /**
     * 供 {@code POST /v2/recall} 注入的定制候选条目（用于测试 summary/impression 丢弃或指定命中）。
     *
     * @param recordId 64 位小写十六进制记录 ID
     * @param revision 修订号
     * @param kind     记录类型（如 {@code observation}、{@code summary}、{@code impression}）
     * @param basis    依据类型（{@code direct} 或 {@code derived}）
     * @param content  正文内容
     */
    record ScriptedRecallHit(String recordId, long revision, String kind, String basis, String content) {}

    private static final class StoredRecord {
        final String recordId;
        final String sourceVenue;
        final String speaker;
        final String occurredAt;
        final String kind;
        final String basis;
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
                String content,
                List<Map.Entry<String, Long>> directSourceRefs) {
            this.recordId = recordId;
            this.sourceVenue = sourceVenue;
            this.speaker = speaker;
            this.occurredAt = occurredAt;
            this.kind = kind;
            this.basis = basis;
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
    private volatile String streamId = UUID.randomUUID().toString();
    private final AtomicLong seqGen = new AtomicLong(0);

    private final Map<String, StoredRecord> records = new ConcurrentHashMap<>();
    private final Map<String, StoredGrant> grants = new ConcurrentHashMap<>();
    private final Map<String, ObjectNode> receiptsByKey = new ConcurrentHashMap<>();
    private final List<ChangeItem> changes = new CopyOnWriteArrayList<>();

    private final List<RecordedHttp> ingestRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> readRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> recallRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> cardsRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> candidateRequests = new CopyOnWriteArrayList<>();

    private final List<ScriptedRecallHit> extraRecallHits = new CopyOnWriteArrayList<>();
    private volatile boolean unavailable;
    private final java.util.concurrent.atomic.AtomicInteger remainingRecallFailures =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private volatile java.util.concurrent.CountDownLatch readBlockEntered;
    private volatile java.util.concurrent.CountDownLatch readBlockRelease;
    private volatile java.util.concurrent.CountDownLatch recallBlockEntered;
    private volatile java.util.concurrent.CountDownLatch recallBlockRelease;
    private final AtomicLong deliveredChangesMaxSeq = new AtomicLong(0);

    /**
     * 启动绑定到回环随机端口的阶段 3A 模拟 Memory v2 服务器。
     *
     * @param normalToken 普通服务凭据
     * @param grantToken  独立授权渠道凭据
     * @param characterId 绑定角色 ID
     * @throws IOException 端口绑定失败时抛出
     */
    Stage3AMockMemoryV2Server(String normalToken, String grantToken, String characterId) throws IOException {
        this.normalToken = normalToken;
        this.grantToken = grantToken;
        this.characterId = characterId;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 32);
        this.server.setExecutor(handlers);
        this.server.createContext("/v2/health", this::handleHealth);
        this.server.createContext("/v2/ingest", this::handleIngest);
        this.server.createContext("/v2/receipts", this::handleReceipts);
        this.server.createContext("/v2/visibility-grants", this::handleVisibilityGrants);
        this.server.createContext("/v2/corrections", this::handleCorrections);
        this.server.createContext("/v2/read", this::handleRead);
        this.server.createContext("/v2/recall", this::handleRecall);
        this.server.createContext("/v2/cards", this::handleCards);
        this.server.createContext("/v2/candidates", this::handleCandidates);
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
     * 切换为新的 {@code stream_id}，用于测试换流后拒绝返回旧材料并报告依赖故障。
     *
     * @return 新的 UUID 流标识
     */
    String rotateStreamId() {
        this.streamId = UUID.randomUUID().toString();
        return this.streamId;
    }

    /**
     * 设置 Memory 不可用故障开关（开启后读/搜端点返回 503）。
     *
     * @param unavailable 是否返回 503
     */
    void setUnavailable(boolean unavailable) {
        this.unavailable = unavailable;
    }

    /**
     * 设置后续若干次 {@code /v2/recall} 请求返回 HTTP 503，用于精确验证只读依赖暂时故障重试。
     *
     * @param count 返回 503 的连续次数
     */
    void failNextRecallAttempts(int count) {
        this.remainingRecallFailures.set(Math.max(0, count));
    }

    /**
     * 阻塞下一次 {@code /v2/read} 请求直至测试放行，用于验证慢读期间控制帧不被阻塞。
     *
     * @param entered 请求进入时触发的门闩
     * @param release 放行请求的门闩
     */
    void blockNextRead(java.util.concurrent.CountDownLatch entered, java.util.concurrent.CountDownLatch release) {
        this.readBlockEntered = entered;
        this.readBlockRelease = release;
    }

    /**
     * 阻塞下一次 {@code /v2/recall} 请求直至测试放行，用于验证慢检索期间控制帧不被阻塞。
     *
     * @param entered 请求进入时触发的门闩
     * @param release 放行请求的门闩
     */
    void blockNextRecall(java.util.concurrent.CountDownLatch entered, java.util.concurrent.CountDownLatch release) {
        this.recallBlockEntered = entered;
        this.recallBlockRelease = release;
    }

    /**
     * 模拟其他进程在 Memory 侧直接撤销指定授权并写入 {@code /v2/changes} 变更流（不经 Alpha 本地控制帧）。
     *
     * @param grantId 待撤销的授权 ID
     * @return 变更流中新生成的序号
     */
    long revokeGrantOutOfBand(String grantId) {
        StoredGrant g = grants.get(grantId);
        if (g == null) {
            throw new IllegalArgumentException("未知 grantId: " + grantId);
        }
        g.active = false;
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, "REVOKE", g.recordId, g.revision, grantId));
        return seq;
    }

    /**
     * 模拟其他进程直接在 Memory 侧撤回指定原文记录并写入 {@code /v2/changes} 变更流（不经 Alpha 本地控制帧）。
     *
     * @param recordId 待撤回的原文记录 ID
     * @return 变更流中新生成的序号
     */
    long retractRecordOutOfBand(String recordId) {
        StoredRecord rec = records.get(recordId);
        if (rec == null) {
            throw new IllegalArgumentException("未知 recordId: " + recordId);
        }
        rec.status = "RETRACTED";
        rec.revision++;
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, "RETRACT", recordId, rec.revision, null));
        return seq;
    }

    /**
     * 等待客户端经 {@code /v2/changes} 至少读取到覆盖 {@code targetSeq} 的变更页。
     *
     * @param targetSeq 目标变更序号
     * @param timeout   最大等待时长
     * @return 是否在超时前观测到覆盖该序号的变更拉取
     * @throws InterruptedException 等待被中断时抛出
     */
    boolean awaitChangesDelivered(long targetSeq, java.time.Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (deliveredChangesMaxSeq.get() >= targetSeq) {
                return true;
            }
            Thread.sleep(50);
        }
        return deliveredChangesMaxSeq.get() >= targetSeq;
    }

    /**
     * 预置一条不属于正常观察消息的派生/印象候选，使 {@code /v2/recall} 与 {@code /v2/read} 可返回供验证过滤逻辑。
     *
     * @param conversationId 所属会话 ID
     * @param kind           {@code summary} 或 {@code impression}
     * @param basis          {@code derived}
     * @param content        正文内容
     * @return 生成的 64 位小写十六进制 record_id
     */
    String seedNonDirectRecord(String conversationId, String kind, String basis, String content) {
        String rid = sha256Hex("seed|" + kind + "|" + content + "|" + System.nanoTime());
        StoredRecord rec = new StoredRecord(rid, conversationId, "MASTER", "2026-12-07T04:00:00Z",
                kind, basis, content, List.of());
        records.put(rid, rec);
        extraRecallHits.add(new ScriptedRecallHit(rid, 1L, kind, basis, content));
        return rid;
    }

    List<RecordedHttp> ingestRequests() {
        return List.copyOf(ingestRequests);
    }

    List<RecordedHttp> readRequests() {
        return List.copyOf(readRequests);
    }

    List<RecordedHttp> recallRequests() {
        return List.copyOf(recallRequests);
    }

    List<RecordedHttp> cardsRequests() {
        return List.copyOf(cardsRequests);
    }

    List<RecordedHttp> candidateRequests() {
        return List.copyOf(candidateRequests);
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
        ingestRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), req));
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
        String occurredAt = req.path("occurred_at").asText("2026-12-07T04:00:00Z");
        String content = req.path("content").asText("");
        String recordId = MockMemoryV2Server.computeRecordId(sourceInstance, eventId);
        StoredRecord rec = new StoredRecord(recordId, conv, speaker, occurredAt,
                "observation", "direct", content, List.of(Map.entry(recordId, 1L)));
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
        String sourceInstance = req.path("source_instance").asText("");
        String eventId = req.path("event_id").asText("");
        String key = sourceInstance + "\u0000" + eventId;
        ObjectNode existing = receiptsByKey.get(key);
        if (existing != null) {
            sendJson(ex, 200, existing.toString());
            return;
        }
        String conv = req.path("context").path("conversation_id").asText("");
        String occurredAt = req.path("occurred_at").asText("2026-12-07T04:00:00Z");
        String content = req.path("content").asText("");
        List<Map.Entry<String, Long>> srcRefs = new ArrayList<>();
        for (JsonNode sr : req.path("source_refs")) {
            srcRefs.add(Map.entry(sr.path("record_id").asText(""), sr.path("revision").asLong(1L)));
        }
        String recordId = MockMemoryV2Server.computeRecordId(sourceInstance, eventId);
        StoredRecord rec = new StoredRecord(recordId, conv, "MASTER", occurredAt,
                req.path("kind").asText("summary"), "inferred", content, srcRefs);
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
        sendJson(ex, 200, receipt.toString());
    }

    private void handleReceipts(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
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
        if (unavailable) {
            sendJson(ex, 503, "{\"code\":\"UNAVAILABLE\"}");
            return;
        }
        java.util.concurrent.CountDownLatch rEnt = this.readBlockEntered;
        java.util.concurrent.CountDownLatch rRel = this.readBlockRelease;
        if (rEnt != null && rRel != null) {
            this.readBlockEntered = null;
            this.readBlockRelease = null;
            rEnt.countDown();
            try {
                rRel.await(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String targetConv = req.path("context").path("conversation_id").asText("");
        String use = req.path("use").asText("CITE");
        // 按 0358280 OpenAPI 优先读取顶层 start/length，兼容 window 对象。
        JsonNode window = req.path("window");
        int winStart = req.has("start") ? req.path("start").asInt(0)
                : (window.isObject() ? window.path("start").asInt(0) : 0);
        int winLen = req.has("length") ? req.path("length").asInt(16_384)
                : (window.isObject() ? window.path("length").asInt(16_384) : 16_384);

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
            items.add(buildOnlineItem(rec, targetConv, use, sliceByCodepoints(rec.content, winStart, winLen)));
        }
        sendJson(ex, 200, resp.toString());
    }

    private void handleRecall(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = readJson(ex);
        recallRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), req));
        if (unavailable || remainingRecallFailures.getAndUpdate(n -> n > 0 ? n - 1 : 0) > 0) {
            sendJson(ex, 503, "{\"code\":\"UNAVAILABLE\"}");
            return;
        }
        java.util.concurrent.CountDownLatch cEnt = this.recallBlockEntered;
        java.util.concurrent.CountDownLatch cRel = this.recallBlockRelease;
        if (cEnt != null && cRel != null) {
            this.recallBlockEntered = null;
            this.recallBlockRelease = null;
            cEnt.countDown();
            try {
                cRel.await(15, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        String targetConv = req.path("context").path("conversation_id").asText("");
        String use = req.path("use").asText("CITE");
        int limit = req.path("limit").asInt(5);
        ObjectNode resp = MAPPER.createObjectNode();
        resp.put("stream_id", streamId);
        resp.put("read_seq", seqGen.get());
        ArrayNode items = resp.putArray("items");
        int count = 0;
        // 先返回预置的非直接候选（若有），便于反例核验增强组将其丢弃。
        for (ScriptedRecallHit hit : extraRecallHits) {
            if (count >= limit) {
                break;
            }
            StoredRecord seeded = records.get(hit.recordId());
            if (seeded != null) {
                items.add(buildOnlineItem(seeded, targetConv, use, hit.content()));
                count++;
            }
        }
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
            items.add(buildOnlineItem(rec, targetConv, use, rec.content));
            count++;
        }
        ObjectNode assessment = resp.putObject("assessment");
        assessment.put("state", items.isEmpty() ? "NOT_FOUND" : "DIRECT");
        assessment.put("sufficient", !items.isEmpty());
        assessment.put("absence_confirmed", false);
        sendJson(ex, 200, resp.toString());
    }

    /**
     * 按 0358280 OpenAPI {@code Item} 契约构造 ONLINE 读/召回返回条目。
     *
     * @param rec        存储记录
     * @param targetConv 目标受众会话 ID
     * @param use        用途（{@code CITE} 或 {@code READ}）
     * @param text       已按窗口切片的正文
     * @return 符合 OpenAPI 的 {@code Item} JSON 节点
     */
    private ObjectNode buildOnlineItem(StoredRecord rec, String targetConv, String use, String text) {
        ObjectNode item = MAPPER.createObjectNode();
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
        item.put("text", text);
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
        return item;
    }

    private void handleCards(HttpExchange ex) throws IOException {
        if (!requireAuth(ex, normalToken)) {
            return;
        }
        JsonNode req = "POST".equalsIgnoreCase(ex.getRequestMethod()) ? readJson(ex) : MAPPER.createObjectNode();
        cardsRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().toString(),
                ex.getRequestHeaders().getFirst("Authorization"), req));
        sendJson(ex, 200, "{\"items\":[]}");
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
        long maxEmittedSeq = 0L;
        ArrayNode items = resp.putArray("items");
        for (ChangeItem c : changes) {
            if (c.seq() > after && c.seq() <= through) {
                ObjectNode it = items.addObject();
                // 严格对齐 Memory 0358280 ChangePage：变更项仅含 seq、op、record_id、revision，不含 grant_id。
                it.put("seq", c.seq());
                it.put("op", c.op());
                it.put("record_id", c.recordId());
                it.put("revision", c.revision());
                maxEmittedSeq = Math.max(maxEmittedSeq, c.seq());
            }
        }
        // 未满页时按正式接口约定 next_after=through。
        resp.put("next_after", Math.max(after, through));
        sendJson(ex, 200, resp.toString());
        // 仅在包含目标变更项的响应页成功写出后再通知测试线程，避免提前放行。
        if (maxEmittedSeq > 0L) {
            deliveredChangesMaxSeq.accumulateAndGet(maxEmittedSeq, Math::max);
        }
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
