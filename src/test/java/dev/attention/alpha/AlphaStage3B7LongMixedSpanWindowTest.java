package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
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
 * 阶段 3B 补充边界（#7 合流核验）：单个合法 {@code MIXED} 事实区间超过 16,384 码点时的连续分窗拼接，
 * 以及任一分窗发生短读时保留待办、绝不静默截断或回退全文。
 */
class AlphaStage3B7LongMixedSpanWindowTest {

    /**
     * 正例：单条 {@code MIXED} 事实区间长度 16,400 码点（超过单次 {@code /v2/read} 上限 16,384），
     * Dreaming 必须拆成多个长度 ≤16,384 的连续窗口读取并完整拼接首尾标记、排除问句前缀后成功发布。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void stitchesSingleMixedFactSpanOver16384CodepointsAcrossWindowsWithoutPrefix(@TempDir Path tempDir)
            throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            // 严格按 0358280 OpenAPI 拒绝单窗 length > 16384 的读请求。
            mem.setEnforceMaxReadLength16384(true);

            String prefix = "问句前缀";
            String head = "HEAD_MARK_";
            String tail = "_TAIL_MARK";
            // 构造总长 16,400 码点的单个事实区间 [4, 16404)，确保超过 16,384。
            String middle = "数".repeat(16_400 - head.length() - tail.length());
            String fullText = prefix + head + middle + tail;
            int spanStart = prefix.codePointCount(0, prefix.length());
            int spanEnd = fullText.codePointCount(0, fullText.length());
            assertEquals(16_400, spanEnd - spanStart);

            cloud.setClassification("HEAD_MARK_", "MIXED", List.of(new int[]{spanStart, spanEnd}));

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1 条超长 MIXED + 31 条普通 FACT = 32 条立即触发 Dreaming。
                JsonNode mixedAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-b7-long-mixed",
                                "2026-12-07T08:00:00Z", "2026-12-07T08:00:01Z", fullText, null)),
                        TIMEOUT);
                pollProgress(harness, mixedAck.path("event_id").asText(),
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b7-pad", 31, 5);

                JsonNode pub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(25));
                assertEquals("PUBLISHED", pub.path("state").asText(), "超长单区间 MIXED 分窗拼接后应成功发布");

                // 核验发往 dream_analyze 的材料完整包含首尾标记且绝不含问句前缀。
                List<Stage3BMockCloudServer.RecordedModelCall> analyzes = cloud.callsFor("dream_analyze");
                assertFalse(analyzes.isEmpty());
                String analyzeBody = analyzes.get(0).rawBody();
                assertTrue(analyzeBody.contains(head) && analyzeBody.contains(tail),
                        "dream_analyze 材料必须完整拼回超过 16,384 码点的首尾内容");
                assertFalse(analyzeBody.contains(prefix),
                        "dream_analyze 不得把 MIXED 的问句前缀带入事实材料");

                // 核验对这条超长记录发起了至少 2 次连续分窗读请求，且每窗 length <= 16384。
                String mixedRecId = mixedAck.path("record_id").asText();
                List<Stage3BMockMemoryV2Server.RecordedHttp> longReads = mem.readRequests().stream()
                        .filter(r -> r.body().toString().contains(mixedRecId))
                        .toList();
                assertTrue(longReads.size() >= 2, "超过 16,384 码点的单个区间必须拆成至少 2 个窗口读取");
                for (Stage3BMockMemoryV2Server.RecordedHttp r : longReads) {
                    int len = r.body().path("length").asInt(16_384);
                    assertTrue(len >= 1 && len <= 16_384, "每次窗口读取 length 必须在 1..16384 之间，实际=" + len);
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例（短读）：当超过 16,384 码点的单个 {@code MIXED} 事实区间在后续分窗读取时发生短读
     * （返回码点数少于请求长度），Dreaming 必须视为材料不完整并保留待办，绝不得静默截断发布或回退全文。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void preservesPendingAndRefusesPublishWhenLongMixedSpanWindowShortReads(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            mem.setEnforceMaxReadLength16384(true);
            // 第二窗（start >= 10000）故意只返回 5 个码点，制造真实短读故障。
            mem.injectShortReadAfterStart(10_000, 5);

            String prefix = "短读前缀";
            String head = "SHORT_HEAD_";
            String tail = "_SHORT_TAIL";
            String middle = "据".repeat(16_400 - head.length() - tail.length());
            String fullText = prefix + head + middle + tail;
            int spanStart = prefix.codePointCount(0, prefix.length());
            int spanEnd = fullText.codePointCount(0, fullText.length());

            cloud.setClassification("SHORT_HEAD_", "MIXED", List.of(new int[]{spanStart, spanEnd}));

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode mixedAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-b7-short-mixed",
                                "2026-12-07T08:10:00Z", "2026-12-07T08:10:01Z", fullText, null)),
                        TIMEOUT);
                pollProgress(harness, mixedAck.path("event_id").asText(),
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b7-spad", 31, 60);

                // 等待后台尝试构建并触发短读保护。
                Thread.sleep(3_000);
                JsonNode st = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("ABSENT", st.path("state").asText(), "分窗短读时绝不得将截断材料发布为 PUBLISHED");
                assertEquals(0, st.path("fact_watermark").asInt(), "短读失败不得推进 fact_watermark");
                assertEquals(32, st.path("pending_count").asInt(), "短读失败必须保留全部待办");
                assertTrue(cloud.callsFor("dream_analyze").stream()
                                .noneMatch(c -> c.rawBody().contains(prefix)),
                        "短读时绝不得回退把带问句前缀的全文送进 dream_analyze");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
