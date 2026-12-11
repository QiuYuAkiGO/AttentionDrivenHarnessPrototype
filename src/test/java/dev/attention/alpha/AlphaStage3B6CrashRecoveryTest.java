package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 契约 B6：三个中断窗口的重启恢复一致性（已提交指针重启直接可见且不重复推进一代）
 * 以及磁盘孤立半成品目录不得被当作已发布代暴露给读者。
 */
class AlphaStage3B6CrashRecoveryTest {

    /**
     * 正例（中断窗口 3）：活动指针事务提交后进程退出并从同一目录重启，
     * 重启后 {@code wiki_status} 直接恢复同一 {@code generation_id}、{@code revision} 与 {@code fact_watermark}，
     * 且不得因缺少进程内完成通知而重复提交候选或再推进一代。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void restoresCommittedGenerationAcrossRestartWithoutRedundantRepublish(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            String committedGenId;
            int candCountBeforeRestart;

            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                sendFactBatch(run1, "group", ALLOWED_GROUP_ID, "100001", "b6-ok", 32, 0);

                JsonNode pub = pollWikiStatus(run1, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("PUBLISHED", pub.path("state").asText());
                committedGenId = pub.path("generation_id").asText();
                assertEquals(1, pub.path("revision").asInt());
                assertEquals(32, pub.path("fact_watermark").asInt());
                candCountBeforeRestart = mem.candidateRequests().size();

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            // 从同一目录重启，验证直接打开原活动代且不重复推进版本。
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                Thread.sleep(1_500);

                JsonNode restored = run2.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("PUBLISHED", restored.path("state").asText());
                assertEquals(committedGenId, restored.path("generation_id").asText(), "重启后应直接恢复同一 generation_id");
                assertEquals(1, restored.path("revision").asInt(), "无新待办时重启不得重复推进版次");
                assertEquals(32, restored.path("fact_watermark").asInt());
                assertEquals(0, restored.path("pending_count").asInt());
                assertEquals(candCountBeforeRestart, mem.candidateRequests().size(), "重启后不得重复提交 /v2/candidates");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例（中断窗口 1）：磁盘 {@code wiki/<scope_key>/<orphan_gen>/} 下预先存在未完成/孤立的页面目录与
     * {@code _index.md}（未写入活动指针事务）时，启动后 {@code wiki_status} 必须忽略该孤立目录保持
     * {@code ABSENT}，绝不扫描磁盘选“最新”作为已发布代。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void ignoresOrphanUncommittedStagingDirectoryOnDisk(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            // 预先在受众目录下放置一个模拟崩溃残留的孤立代目录与半成品文件。
            String convId = groupConversationId(ALLOWED_GROUP_ID);
            String scopeKey = computeScopeKey(CHARACTER_ID, mem.streamId(), convId);
            String orphanGen = UUID.randomUUID().toString();
            Path orphanDir = tempDir.resolve("state").resolve("wiki").resolve(scopeKey).resolve(orphanGen);
            Files.createDirectories(orphanDir);
            Files.writeString(orphanDir.resolve("_index.md"), "# 专题索引\n\n- [[orphan]]\u3000孤立未提交\n",
                    StandardCharsets.UTF_8);
            Files.writeString(orphanDir.resolve("manifest.json"),
                    "{\"format_version\":1,\"generation_id\":\"" + orphanGen + "\",\"revision\":99,\"fact_watermark\":999,\"files\":{}}",
                    StandardCharsets.UTF_8);

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode st = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("ABSENT", st.path("state").asText(), "未提交指针的磁盘孤立目录绝不得被当作已发布代");
                assertTrue(st.path("generation_id").isNull(), "孤立目录的 generation_id 不得进入活动视图");
                assertEquals(0, st.path("revision").asInt());
                assertEquals(0, st.path("fact_watermark").asInt());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
