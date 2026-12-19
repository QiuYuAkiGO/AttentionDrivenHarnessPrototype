package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 补充契约（#7 真实模型联调）：核验 {@code dream_analyze} 与 {@code dream_organize} 实际 HTTP 请求
 * 携带各自专用的操作提示（而非落入前台 {@code EXEC_PROMPT}），以及后台收到前台 {@code kind:notify} 形状时
 * 拒绝发布、保留待办与水位且零候选提交。
 */
class AlphaStage3B8DreamPromptContractTest {

    /**
     * 正例：模拟真实模型按实际 HTTP 请求中的操作指令（而非仅凭 operation 名）决定输出形状——
     * 仅当 {@code dream_analyze} 指令明确要求 {@code notes}/{@code refs} 且不含前台 {@code notify/checkpoint}
     * 模板时才返回合法 {@code notes:[{text,refs}]}，仅当 {@code dream_organize} 指令明确要求
     * {@code pages}/{@code facts}/{@code links} 且不含前台模板时才返回合法 {@code pages}，最终成功发布。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void sendsDedicatedDreamInstructionsAndPublishesFromSchemaPromptedOutput(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            // 仅当实际 HTTP 请求携带专用 dream_analyze 提示词时才返回合法 notes，否则模拟真实模型落回前台 notify 形态。
            cloud.setHandler("dream_analyze", payload -> {
                String raw = lastCallRaw(cloud, "dream_analyze");
                boolean hasSchema = raw.contains("notes") && raw.contains("refs");
                boolean looksForeground = raw.contains("\"kind\":\"notify\"") || raw.contains("checkpoint");
                if (!hasSchema || looksForeground) {
                    return "{\"eventId\":\"fg-fallback\",\"kind\":\"notify\",\"index\":0,\"value\":\"已记录\",\"checkpoint\":\"notified\"}";
                }
                ArrayNode refs = collectInputFactRefs(payload.path("batch_sources"));
                ObjectNode root = AlphaProcessHarness.MAPPER.createObjectNode();
                ArrayNode notes = root.putArray("notes");
                ObjectNode n = notes.addObject();
                n.put("text", "依据专用分析提示汇总的精确一手事实");
                n.set("refs", refs);
                return root.toString();
            });

            // 仅当实际 HTTP 请求携带专用 dream_organize 提示词时才返回合法 pages，否则落回前台 notify 形态。
            cloud.setHandler("dream_organize", payload -> {
                String raw = lastCallRaw(cloud, "dream_organize");
                boolean hasSchema = raw.contains("pages") && raw.contains("facts") && raw.contains("links");
                boolean looksForeground = raw.contains("\"kind\":\"notify\"") || raw.contains("checkpoint");
                if (!hasSchema || looksForeground) {
                    return "{\"eventId\":\"fg-fallback\",\"kind\":\"notify\",\"index\":0,\"value\":\"已记录\",\"checkpoint\":\"notified\"}";
                }
                ArrayNode refs = collectInputFactRefs(payload.path("batch_sources"));
                ObjectNode root = AlphaProcessHarness.MAPPER.createObjectNode();
                ArrayNode pages = root.putArray("pages");
                ObjectNode page = pages.addObject();
                page.put("name", "ops-notes");
                page.put("title", "运维记录");
                page.put("description", "记录本受众已核验事实");
                ArrayNode facts = page.putArray("facts");
                ObjectNode f = facts.addObject();
                f.put("text", "经专用整理提示产出的专题事实");
                f.set("refs", refs);
                page.putArray("links");
                return root.toString();
            });

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b8-ok", 32, 0);

                JsonNode pub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("PUBLISHED", pub.path("state").asText(),
                        "dream_analyze 与 dream_organize 均须携带专用提示词使模型产出合法 JSON 并完成发布");
                assertEquals(32, pub.path("fact_watermark").asInt());
                assertEquals(0, pub.path("pending_count").asInt());

                assertFalse(cloud.callsFor("dream_analyze").isEmpty(), "应发出 dream_analyze 请求");
                assertFalse(cloud.callsFor("dream_organize").isEmpty(), "应发出 dream_organize 请求");
                String analyzeRaw = cloud.callsFor("dream_analyze").get(0).rawBody();
                String organizeRaw = cloud.callsFor("dream_organize").get(0).rawBody();
                assertTrue(analyzeRaw.contains("notes") && analyzeRaw.contains("refs"),
                        "dream_analyze 实际 HTTP 请求须包含 notes/refs 输出契约提示");
                assertTrue(organizeRaw.contains("pages") && organizeRaw.contains("facts") && organizeRaw.contains("links"),
                        "dream_organize 实际 HTTP 请求须包含 pages/facts/links 输出契约提示");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：当后台 {@code dream_analyze} 收到真实故障中的前台 {@code kind:notify} 回复形状时，
     * 必须拒绝发布、保留全部待办与原事实水位，且绝不向 Memory 提交任何候选。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsForegroundNotifyShapeDuringDreamingAndPreservesPendingAndWatermark(@TempDir Path tempDir)
            throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            // 复现真实模型落入前台 EXEC_PROMPT 时的返回形态。
            cloud.setHandler("dream_analyze", payload ->
                    "{\"eventId\":\"fg-1\",\"kind\":\"notify\",\"index\":0,\"value\":\"已记录：收到\",\"checkpoint\":\"notified\"}");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b8-bad", 32, 0);
                Thread.sleep(2_500);

                assertFalse(cloud.callsFor("dream_analyze").isEmpty(), "满 32 条后应已尝试调用 dream_analyze");
                assertTrue(mem.candidateRequests().isEmpty(), "收到前台 notify 形状时绝不得提交任何 /v2/candidates");
                JsonNode st = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("ABSENT", st.path("state").asText(), "非法的 dream_analyze 回包绝不得推进发布状态");
                assertEquals(0, st.path("fact_watermark").asInt(), "拒绝后 fact_watermark 必须保持为 0");
                assertEquals(32, st.path("pending_count").asInt(), "拒绝后待办必须完整保留");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 获取指定操作最近一次记录到的完整 HTTP 请求体，用于检验实际下发的提示词指令。
     *
     * @param cloud     模拟云端模型桩
     * @param operation 目标操作名
     * @return 最近一次请求体原始文本
     */
    private static String lastCallRaw(Stage3BMockCloudServer cloud, String operation) {
        List<AlphaMcpMockCloudServer.CapturedRequest> list = cloud.callsFor(operation);
        return list.isEmpty() ? "" : list.get(list.size() - 1).rawBody();
    }

    /**
     * 从 {@code input.facts}（或整个 {@code input}）提取精确的 {@code {record_id, revision}} 引用列表。
     *
     * @param input 请求载荷中的 {@code input} 节点
     * @return 去重后的精确引用数组
     */
    private static ArrayNode collectInputFactRefs(JsonNode input) {
        ArrayNode out = AlphaProcessHarness.MAPPER.createArrayNode();
        JsonNode root = input.has("facts") ? input.path("facts") : input;
        collectRefsRecursive(root, out);
        return out;
    }

    private static void collectRefsRecursive(JsonNode node, ArrayNode out) {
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
            node.fields().forEachRemaining(e -> collectRefsRecursive(e.getValue(), out));
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectRefsRecursive(child, out);
            }
        }
    }
}
