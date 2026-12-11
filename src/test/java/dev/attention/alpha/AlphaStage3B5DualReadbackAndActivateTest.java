package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 契约 B5：提交活动指针前按精确 {@code revision} 执行双份回读核验（本地字节 + Memory 副本 + 哈希与依赖），
 * 以及双份回读字节不符时拒绝切换活动指针并保留待办与旧水位。
 */
class AlphaStage3B5DualReadbackAndActivateTest {

    /**
     * 正例：候选写入后，Harness 通过 {@code POST /v2/read} 携带明确 {@code revision} 回读每一页并校验一致，
     * 随后在同一事务内切换活动代并推进 {@code fact_watermark}、清零本批 {@code pending_count}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void performsExplicitRevisionDualReadbackBeforeActivatingPointer(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b5-ok", 32, 0);

                JsonNode pub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("PUBLISHED", pub.path("state").asText());
                assertEquals(1, pub.path("revision").asInt());
                assertEquals(32, pub.path("fact_watermark").asInt());
                assertEquals(0, pub.path("pending_count").asInt());

                // 必须观测到携带明确 revision 的 POST /v2/read（用于双份回读已提交的候选页）。
                assertTrue(mem.readRequests().stream().anyMatch(r -> {
                    JsonNode targets = r.body().path("targets");
                    if (!targets.isArray()) {
                        return false;
                    }
                    for (JsonNode t : targets) {
                        if (t.hasNonNull("revision") && t.path("revision").asLong() >= 1L) {
                            return true;
                        }
                    }
                    return false;
                }), "双份回读必须按清单明确的 revision 向 POST /v2/read 核验 Memory 副本");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：当 Memory 回读返回的页面字节与本地暂存 Markdown 不一致（哈希/内容篡改）时，
     * 必须拒绝激活活动指针：{@code wiki_status} 保持 {@code ABSENT}、{@code fact_watermark=0}、待办保留。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsActivationWhenMemoryDualReadbackBytesMismatchLocalStaging(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            // 篡改 Memory 对 _index 的回读正文，制造本地字节与远端字节不符。
            mem.tamperReadbackForTopic("_index", "# 专题索引\n\n- [[tampered]]\u3000被篡改的正文\n");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b5-bad", 32, 0);
                // 等待后台尝试提交并触发双份回读校验失败。
                Thread.sleep(3_000);

                assertFalse(mem.candidateRequests().isEmpty(), "应已尝试提交候选");
                assertFalse(mem.readRequests().isEmpty(), "应已执行双份回读");
                JsonNode st = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("ABSENT", st.path("state").asText(), "双份回读字节不符时绝不得切换活动代");
                assertTrue(st.path("generation_id").isNull());
                assertEquals(0, st.path("fact_watermark").asInt(), "未通过双份回读不得推进 fact_watermark");
                assertEquals(32, st.path("pending_count").asInt(), "拒绝激活后待办必须保留");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
