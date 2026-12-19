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
 * 覆盖阶段二全部 Memory v2 路由（health、ingest、receipts、visibility-grants、revoke、corrections、read、changes）的回环桩。
 */
final class Stage2MockMemoryV2Server implements AutoCloseable {

    private static final ObjectMapper MAPPER = AlphaProcessHarness.MAPPER;

    /**
     * 记录发往 Memory v2 的单次 HTTP 请求（含鉴权头、路径与解析后的请求体）。
     *
     * @param method 原始 HTTP 方法
     * @param path   原始请求路径
     * @param auth   Authorization 请求头
     * @param body   解析后的 JSON 正文（GET 时为空对象）
     */
    record RecordedHttp(String method, String path, String auth, JsonNode body) {}

    private static final class StoredRecord {
        final String recordId;
        final String sourceVenue;
        final String speaker;
        final String occurredAt;
        long revision;
        String content;
        String status;

        StoredRecord(String recordId, String sourceVenue, String speaker, String occurredAt, String content) {
            this.recordId = recordId;
            this.sourceVenue = sourceVenue;
            this.speaker = speaker;
            this.occurredAt = occurredAt;
            this.revision = 1L;
            this.content = content;
            this.status = "ONLINE";
        }
    }

    private static final class StoredGrant {
        final String grantId;
        final String recordId;
        final long revision;
        final String targetConversationId;
        final String use;
        final String authorPeerId;
        boolean active = true;

        StoredGrant(String grantId, String recordId, long revision, String targetConversationId, String use, String authorPeerId) {
            this.grantId = grantId;
            this.recordId = recordId;
            this.revision = revision;
            this.targetConversationId = targetConversationId;
            this.use = use;
            this.authorPeerId = authorPeerId;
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

    private final List<RecordedHttp> ingestRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> grantRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> revokeRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> correctionRequests = new CopyOnWriteArrayList<>();
    private final List<RecordedHttp> readRequests = new CopyOnWriteArrayList<>();
    private final Map<String, HttpFailure> postFailuresByEventId = new ConcurrentHashMap<>();
    private final Map<String, Boolean> receipt503ByEventId = new ConcurrentHashMap<>();
    private volatile boolean strictMasterRole;

    private record HttpFailure(int status, String body) {}

    /**
     * 启动绑定到回环随机端口的阶段二模拟 Memory v2 服务器。
     *
     * @param normalToken 普通服务凭据
     * @param grantToken  独立作者授权渠道凭据
     * @param characterId 绑定角色 ID
     * @throws IOException 端口绑定失败时抛出
     */
    Stage2MockMemoryV2Server(String normalToken, String grantToken, String characterId) throws IOException {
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
        this.server.createContext("/v2/changes", this::handleChanges);
        this.server.start();
    }

    /**
     * 返回回环服务根地址。
     *
     * @return {@code http://127.0.0.1:<port>}
     */
    String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * 返回当前实例的固定流 ID。
     *
     * @return UUID 流标识
     */
    String streamId() {
        return streamId;
    }

    /**
     * 返回所有发往 {@code POST /v2/ingest} 的请求记录。
     *
     * @return 入账请求列表
     */
    List<RecordedHttp> ingestRequests() {
        return List.copyOf(ingestRequests);
    }

    /**
     * 开启或关闭严格单 MASTER 角色校验；开启后非精确 {@code "MASTER"} 的 POST 一律返回 400 {@code INVALID_INPUT/role}。
     *
     * @param strict 是否开启严格校验
     */
    void setStrictMasterRole(boolean strict) {
        this.strictMasterRole = strict;
    }

    /**
     * 为指定 {@code event_id} 注入一次 POST 失败响应（消费后即清除）。
     *
     * @param eventId 目标事件键
     * @param status  HTTP 状态码
     * @param body    JSON 错误体
     */
    void failNextPost(String eventId, int status, String body) {
        postFailuresByEventId.put(eventId, new HttpFailure(status, body));
    }

    /**
     * 控制指定 {@code event_id} 的 {@code GET /v2/receipts} 是否返回 503。
     *
     * @param eventId 目标事件键
     * @param fail    是否返回 503
     */
    void setReceipt503(String eventId, boolean fail) {
        if (fail) {
            receipt503ByEventId.put(eventId, Boolean.TRUE);
        } else {
            receipt503ByEventId.remove(eventId);
        }
    }

    /**
     * 清空已记录的 HTTP 请求日志，便于重启后单独断言新一轮请求。
     */
    void clearRequestLogs() {
        ingestRequests.clear();
        grantRequests.clear();
        revokeRequests.clear();
        correctionRequests.clear();
        readRequests.clear();
    }

    /**
     * 校验严格模式下 POST 请求体的 {@code context.role} 是否为精确大写的 {@code "MASTER"}。
     *
     * @param ex  HTTP 交换上下文
     * @param req 解析后的请求 JSON
     * @return 校验通过返回 {@code true}；否则写出 400 并返回 {@code false}
     * @throws IOException 写入异常
     */
    private boolean checkRoleIfStrict(HttpExchange ex, JsonNode req) throws IOException {
        if (!strictMasterRole) {
            return true;
        }
        JsonNode roleNode = req.path("context").path("role");
        if (!roleNode.isTextual() || !"MASTER".equals(roleNode.asText())) {
            sendJson(ex, 400, "{\"code\":\"INVALID_INPUT\",\"field\":\"role\"}");
            return false;
        }
        return true;
    }

    /**
     * 返回所有发往 {@code POST /v2/visibility-grants} 的请求记录。
     *
     * @return 授权请求列表
     */
    List<RecordedHttp> grantRequests() {
        return List.copyOf(grantRequests);
    }

    /**
     * 返回所有发往 {@code POST /v2/visibility-grants/{id}/revoke} 的请求记录。
     *
     * @return 撤权请求列表
     */
    List<RecordedHttp> revokeRequests() {
        return List.copyOf(revokeRequests);
    }

    /**
     * 返回所有发往 {@code POST /v2/corrections} 的请求记录。
     *
     * @return 修订请求列表
     */
    List<RecordedHttp> correctionRequests() {
        return List.copyOf(correctionRequests);
    }

    /**
     * 返回所有发往 {@code POST /v2/read} 的请求记录。
     *
     * @return 读请求列表
     */
    List<RecordedHttp> readRequests() {
        return List.copyOf(readRequests);
    }

    /**
     * 处理 {@code GET /v2/health} 健康握手请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 写入异常
     */
    private void handleHealth(HttpExchange ex) throws IOException {
        try {
            if (!checkToken(ex, normalToken)) return;
            ObjectNode body = MAPPER.createObjectNode();
            body.put("api_major", 2);
            body.put("status", "TEXT_READY");
            body.put("character_id", characterId);
            body.put("stream_id", streamId);
            body.put("head_seq", seqGen.get());
            ArrayNode caps = body.putArray("capabilities");
            MockMemoryV2Server.REQUIRED_CAPABILITIES.forEach(caps::add);
            sendJson(ex, 200, MAPPER.writeValueAsString(body));
        } finally {
            ex.close();
        }
    }

    /**
     * 处理 {@code POST /v2/ingest} 原文入账请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 读写异常
     */
    private synchronized void handleIngest(HttpExchange ex) throws IOException {
        try {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!checkToken(ex, normalToken)) return;
            JsonNode req = readJson(ex);
            ingestRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().getPath(), auth, req));
            if (!checkRoleIfStrict(ex, req)) return;
            String src = req.path("source_instance").asText();
            String eventId = req.path("event_id").asText();
            HttpFailure injected = postFailuresByEventId.remove(eventId);
            if (injected != null) {
                sendJson(ex, injected.status(), injected.body());
                return;
            }
            String key = src + "\u0000" + eventId;
            if (receiptsByKey.containsKey(key)) {
                sendJson(ex, 200, MAPPER.writeValueAsString(receiptsByKey.get(key)));
                return;
            }
            String recordId = MockMemoryV2Server.computeRecordId(src, eventId);
            long seq = seqGen.incrementAndGet();
            StoredRecord rec = new StoredRecord(
                    recordId,
                    req.path("source_venue").asText(),
                    req.path("speaker").asText(),
                    req.path("occurred_at").asText("2026-12-07T04:00:00Z"),
                    req.path("content").asText());
            records.put(recordId, rec);
            changes.add(new ChangeItem(seq, "INGEST", recordId, 1L, null));
            ObjectNode receipt = makeReceipt(recordId, 1L, seq, null);
            receiptsByKey.put(key, receipt);
            sendJson(ex, 200, MAPPER.writeValueAsString(receipt));
        } finally {
            ex.close();
        }
    }

    /**
     * 处理 {@code GET /v2/receipts} 幂等回执查询请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 写入异常
     */
    private void handleReceipts(HttpExchange ex) throws IOException {
        try {
            if (!checkToken(ex, normalToken)) return;
            Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
            String eventId = params.getOrDefault("event_id", "");
            if (Boolean.TRUE.equals(receipt503ByEventId.get(eventId))) {
                sendJson(ex, 503, "{\"code\":\"STORAGE_UNAVAILABLE\"}");
                return;
            }
            String key = params.getOrDefault("source_instance", "") + "\u0000" + eventId;
            ObjectNode receipt = receiptsByKey.get(key);
            if (receipt == null) {
                sendJson(ex, 200, "{\"status\":\"NOT_FOUND\"}");
            } else {
                sendJson(ex, 200, MAPPER.writeValueAsString(receipt));
            }
        } finally {
            ex.close();
        }
    }

    /**
     * 分发 {@code /v2/visibility-grants} 授权与 {@code /v2/visibility-grants/{grant_id}/revoke} 撤权请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 读写异常
     */
    private synchronized void handleVisibilityGrants(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!checkToken(ex, grantToken)) return;
            JsonNode req = readJson(ex);
            if (path.endsWith("/revoke")) {
                revokeRequests.add(new RecordedHttp(ex.getRequestMethod(), path, auth, req));
                if (!checkRoleIfStrict(ex, req)) return;
                HttpFailure injected = postFailuresByEventId.remove(req.path("event_id").asText());
                if (injected != null) {
                    sendJson(ex, injected.status(), injected.body());
                    return;
                }
                handleRevokeGrant(ex, path, req);
            } else {
                grantRequests.add(new RecordedHttp(ex.getRequestMethod(), path, auth, req));
                if (!checkRoleIfStrict(ex, req)) return;
                HttpFailure injected = postFailuresByEventId.remove(req.path("event_id").asText());
                if (injected != null) {
                    sendJson(ex, injected.status(), injected.body());
                    return;
                }
                handleCreateGrant(ex, req);
            }
        } finally {
            ex.close();
        }
    }

    /**
     * 校验并创建跨会话可见性授权。
     *
     * @param ex  HTTP 交换上下文
     * @param req 授权请求体
     * @throws IOException 写入异常
     */
    private void handleCreateGrant(HttpExchange ex, JsonNode req) throws IOException {
        String src = req.path("source_instance").asText();
        String eventId = req.path("event_id").asText();
        String key = src + "\u0000" + eventId;
        if (receiptsByKey.containsKey(key)) {
            sendJson(ex, 200, MAPPER.writeValueAsString(receiptsByKey.get(key)));
            return;
        }
        String recordId = req.path("source_ref").path("record_id").asText();
        long rev = req.path("source_ref").path("revision").asLong();
        String targetConv = req.path("target_conversation_id").asText();
        String use = req.path("use").asText();
        String peerId = req.path("context").path("qq").path("peer_id").asText();
        StoredRecord rec = records.get(recordId);
        // 核验来源记录存在、当前修订在线、发起私聊对端即原作者且目标不同于原会话。
        if (rec == null || !"ONLINE".equals(rec.status) || rec.revision != rev || !rec.speaker.equals(peerId)) {
            sendJson(ex, 403, "{\"code\":\"FORBIDDEN\"}");
            return;
        }
        if (rec.sourceVenue.equals(targetConv)) {
            sendJson(ex, 422, "{\"code\":\"INVALID_FIELD\",\"field\":\"target_conversation_id\"}");
            return;
        }
        boolean duplicate = grants.values().stream().anyMatch(g ->
                g.active && g.recordId.equals(recordId) && g.revision == rev
                        && g.targetConversationId.equals(targetConv) && g.use.equals(use));
        if (duplicate) {
            sendJson(ex, 409, "{\"code\":\"GRANT_EXISTS\"}");
            return;
        }
        String grantId = sha256Hex(src + ":" + eventId);
        long seq = seqGen.incrementAndGet();
        grants.put(grantId, new StoredGrant(grantId, recordId, rev, targetConv, use, peerId));
        changes.add(new ChangeItem(seq, "GRANT", recordId, rev, grantId));
        ObjectNode receipt = makeReceipt(recordId, rev, seq, grantId);
        receiptsByKey.put(key, receipt);
        sendJson(ex, 200, MAPPER.writeValueAsString(receipt));
    }

    /**
     * 校验并撤销指定 {@code grant_id} 的可见性授权。
     *
     * @param ex   HTTP 交换上下文
     * @param path 含 grant_id 的请求路径
     * @param req  撤权请求体
     * @throws IOException 写入异常
     */
    private void handleRevokeGrant(HttpExchange ex, String path, JsonNode req) throws IOException {
        String prefix = "/v2/visibility-grants/";
        String grantId = path.substring(prefix.length(), path.length() - "/revoke".length());
        String key = req.path("source_instance").asText() + "\u0000" + req.path("event_id").asText();
        if (receiptsByKey.containsKey(key)) {
            sendJson(ex, 200, MAPPER.writeValueAsString(receiptsByKey.get(key)));
            return;
        }
        StoredGrant grant = grants.get(grantId);
        String peerId = req.path("context").path("qq").path("peer_id").asText();
        if (grant == null || !grant.authorPeerId.equals(peerId)) {
            sendJson(ex, 403, "{\"code\":\"FORBIDDEN\"}");
            return;
        }
        if (!grant.active) {
            sendJson(ex, 409, "{\"code\":\"GRANT_INACTIVE\"}");
            return;
        }
        grant.active = false;
        long seq = seqGen.incrementAndGet();
        changes.add(new ChangeItem(seq, "REVOKE", grant.recordId, grant.revision, grantId));
        ObjectNode receipt = makeReceipt(grant.recordId, grant.revision, seq, grantId);
        receiptsByKey.put(key, receipt);
        sendJson(ex, 200, MAPPER.writeValueAsString(receipt));
    }

    /**
     * 处理 {@code POST /v2/corrections} 来源原文更正或撤回请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 读写异常
     */
    private synchronized void handleCorrections(HttpExchange ex) throws IOException {
        try {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!checkToken(ex, normalToken)) return;
            JsonNode req = readJson(ex);
            correctionRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().getPath(), auth, req));
            if (!checkRoleIfStrict(ex, req)) return;
            HttpFailure injected = postFailuresByEventId.remove(req.path("event_id").asText());
            if (injected != null) {
                sendJson(ex, injected.status(), injected.body());
                return;
            }
            String key = req.path("source_instance").asText() + "\u0000" + req.path("event_id").asText();
            if (receiptsByKey.containsKey(key)) {
                sendJson(ex, 200, MAPPER.writeValueAsString(receiptsByKey.get(key)));
                return;
            }
            String recordId = req.path("record_id").asText();
            long expectedRev = req.path("expected_revision").asLong();
            String op = req.path("operation").asText();
            StoredRecord rec = records.get(recordId);
            String conv = req.path("context").path("conversation_id").asText();
            String actor = req.path("context").path("actor_id").asText();
            if (rec == null || !rec.sourceVenue.equals(conv) || !rec.speaker.equals(actor)) {
                sendJson(ex, 403, "{\"code\":\"FORBIDDEN\"}");
                return;
            }
            if (rec.revision != expectedRev || !"ONLINE".equals(rec.status)) {
                sendJson(ex, 409, "{\"code\":\"REVISION_CONFLICT\"}");
                return;
            }
            rec.revision += 1;
            if ("REPLACE".equals(op)) {
                rec.content = req.path("content").asText();
            } else if ("RETRACT".equals(op)) {
                rec.status = "RETRACTED";
            }
            long seq = seqGen.incrementAndGet();
            changes.add(new ChangeItem(seq, op, recordId, rec.revision, null));
            ObjectNode receipt = makeReceipt(recordId, rec.revision, seq, null);
            receiptsByKey.put(key, receipt);
            sendJson(ex, 200, MAPPER.writeValueAsString(receipt));
        } finally {
            ex.close();
        }
    }

    /**
     * 处理 {@code POST /v2/read} 受众权限过滤与证据回读请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 读写异常
     */
    private synchronized void handleRead(HttpExchange ex) throws IOException {
        try {
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            if (!checkToken(ex, normalToken)) return;
            JsonNode req = readJson(ex);
            readRequests.add(new RecordedHttp(ex.getRequestMethod(), ex.getRequestURI().getPath(), auth, req));
            if (!checkRoleIfStrict(ex, req)) return;
            String audience = req.path("context").path("conversation_id").asText();
            String use = req.path("use").asText("CITE");

            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("stream_id", streamId);
            resp.put("read_seq", seqGen.get());
            ArrayNode items = resp.putArray("items");
            for (JsonNode target : req.path("targets")) {
                String recId = target.path("record_id").asText();
                StoredRecord rec = records.get(recId);
                if (rec == null) continue;
                boolean sameVenue = rec.sourceVenue.equals(audience);
                boolean grantedCite = grants.values().stream().anyMatch(g ->
                        g.active && g.recordId.equals(recId) && g.revision == rec.revision
                                && g.targetConversationId.equals(audience) && "CITE".equals(g.use));
                boolean grantedRead = grantedCite || grants.values().stream().anyMatch(g ->
                        g.active && g.recordId.equals(recId) && g.revision == rec.revision
                                && g.targetConversationId.equals(audience) && "READ".equals(g.use));
                boolean allowed = sameVenue || ("READ".equals(use) ? grantedRead : grantedCite);
                if (!allowed) continue;
                if (!"ONLINE".equals(rec.status)) {
                    ObjectNode tomb = items.addObject();
                    tomb.put("status", rec.status);
                    ObjectNode ref = tomb.putObject("ref");
                    ref.put("record_id", rec.recordId);
                    ref.put("revision", rec.revision);
                    continue;
                }
                ObjectNode item = items.addObject();
                ObjectNode ref = item.putObject("ref");
                ref.put("record_id", rec.recordId);
                ref.put("revision", rec.revision);
                item.putArray("source_refs").add(ref.deepCopy());
                item.put("status", "ONLINE");
                item.put("kind", "observation");
                item.put("basis", "direct");
                item.put("view", "L1");
                item.put("text", rec.content);
                item.put("occurred_at", rec.occurredAt);
                item.put("speaker", rec.speaker);
                item.put("source_venue", rec.sourceVenue);
                // 仅同会话或显式 CITE 授权返回精确匹配的 citation_scope；纯 READ 仅标记 use=READ。
                if (sameVenue || grantedCite) {
                    item.put("citation_scope", audience);
                    item.put("use", "CITE");
                } else {
                    item.put("use", "READ");
                }
            }
            sendJson(ex, 200, MAPPER.writeValueAsString(resp));
        } finally {
            ex.close();
        }
    }

    /**
     * 处理 {@code GET /v2/changes} 变更游标增量拉取请求。
     *
     * @param ex HTTP 交换上下文
     * @throws IOException 写入异常
     */
    private void handleChanges(HttpExchange ex) throws IOException {
        try {
            if (!checkToken(ex, normalToken)) return;
            Map<String, String> params = parseQuery(ex.getRequestURI().getRawQuery());
            long after = Long.parseLong(params.getOrDefault("after", "0"));
            long through = seqGen.get();
            ObjectNode resp = MAPPER.createObjectNode();
            resp.put("stream_id", streamId);
            resp.put("through", through);
            long nextAfter = after;
            ArrayNode items = resp.putArray("items");
            for (ChangeItem ch : changes) {
                if (ch.seq() > after && ch.seq() <= through) {
                    ObjectNode node = items.addObject();
                    node.put("seq", ch.seq());
                    node.put("op", ch.op());
                    node.put("record_id", ch.recordId());
                    node.put("revision", ch.revision());
                    if (ch.grantId() != null) {
                        node.put("grant_id", ch.grantId());
                    }
                    nextAfter = ch.seq();
                }
            }
            resp.put("next_after", nextAfter);
            sendJson(ex, 200, MAPPER.writeValueAsString(resp));
        } finally {
            ex.close();
        }
    }

    /**
     * 校验请求是否携带预期的 Bearer 凭据。
     *
     * @param ex       HTTP 交换上下文
     * @param expected 预期令牌明文
     * @return 校验通过返回 true，否则写回 401 并返回 false
     * @throws IOException 写入异常
     */
    private static boolean checkToken(HttpExchange ex, String expected) throws IOException {
        String auth = ex.getRequestHeaders().getFirst("Authorization");
        if (!("Bearer " + expected).equals(auth)) {
            sendJson(ex, 401, "{\"code\":\"UNAUTHENTICATED\"}");
            return false;
        }
        return true;
    }

    /**
     * 构造标准 Memory v2 {@code DURABLE} 回执 JSON 对象。
     *
     * @param recordId 记录 ID
     * @param revision 修订号
     * @param seq      全局序号
     * @param grantId  可选授权 ID
     * @return 回执 JSON 对象
     */
    private static ObjectNode makeReceipt(String recordId, long revision, long seq, String grantId) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("status", "DURABLE");
        node.put("record_id", recordId);
        node.put("revision", revision);
        node.put("seq", seq);
        if (grantId != null) {
            node.put("grant_id", grantId);
        }
        return node;
    }

    /**
     * 读取并解析 HTTP 请求体为 JSON 树。
     *
     * @param ex HTTP 交换上下文
     * @return 解析后的 JSON 树
     * @throws IOException 读取异常
     */
    private static JsonNode readJson(HttpExchange ex) throws IOException {
        String raw = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        return MAPPER.readTree(raw);
    }

    /**
     * 解析 URL 查询参数映射。
     *
     * @param rawQuery 原始查询串
     * @return 解码后的键值映射
     */
    private static Map<String, String> parseQuery(String rawQuery) {
        Map<String, String> params = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isEmpty()) return params;
        for (String pair : rawQuery.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                params.put(
                        URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8));
            }
        }
        return params;
    }

    /**
     * 计算字符串的 64 位小写十六进制 SHA-256 摘要。
     *
     * @param text 输入文本
     * @return 十六进制摘要
     */
    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 写回 UTF-8 JSON HTTP 响应。
     *
     * @param ex     HTTP 交换上下文
     * @param status HTTP 状态码
     * @param json   响应正文
     * @throws IOException 写入异常
     */
    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    /**
     * 停止回环模拟 Memory v2 服务器。
     */
    @Override
    public void close() {
        server.stop(0);
        handlers.shutdownNow();
    }
}
