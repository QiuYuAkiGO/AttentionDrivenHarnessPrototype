package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 契约 B3：冻结输入并依次执行 {@code dream_analyze} → {@code dream_organize}，
 * 全部事实撤回后允许发布 {@code EMPTY}（不向 Memory 发送空 {@code source_refs}），
 * 以及前台到达时立即撤销后台提交资格并让出单槽、拒绝有有效事实时返回空 {@code pages}。
 */
class AlphaStage3B3FreezeAndPreemptTest {

    /**
     * 正例：当受众的全部已登记事实均经 {@code RETRACT} 撤回、核验后已无可发布事实时，
     * Dreaming 发布 {@code state=EMPTY}、推进 {@code fact_watermark} 且不向 {@code /v2/candidates} 发送空来源候选。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void publishesEmptyGenerationWithoutSubmittingCandidatesWhenAllFactsRetracted(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 投递 16 条 FACT 并全部 RETRACT（共 32 条事实变更，满足 ≥32 即时触发，但有效事实为 0）。
                List<String> recordIds = new ArrayList<>();
                for (int i = 1; i <= 16; i++) {
                    String ts = String.format("2026-12-07T08:00:%02dZ", i);
                    JsonNode ack = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-b3-empty-" + i,
                                    ts, ts, "即将撤回的事实#" + i, null)),
                            TIMEOUT);
                    recordIds.add(ack.path("record_id").asText());
                    awaitAnalysis(harness, ack.path("event_id").asText());
                }
                var facts = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> n.path("pending_count").asInt() == 16, Duration.ofSeconds(5));
                assertEquals(16, facts.path("pending_count").asInt(), facts::toString);
                for (int i = 0; i < recordIds.size(); i++) {
                    JsonNode corr = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-b3-ret-" + (i + 1),
                                    recordIds.get(i), 1L, "RETRACT", null, "全部作废")),
                            TIMEOUT);
                    assertEquals("DURABLE", corr.path("state").asText());
                }

                JsonNode emptySt = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "EMPTY".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("EMPTY", emptySt.path("state").asText(), "全部事实撤回后应发布 EMPTY 代");
                assertFalse(emptySt.path("generation_id").isNull(), "EMPTY 代仍应有不可复用的 generation_id");
                assertTrue(emptySt.path("fact_watermark").asInt() >= 32, "EMPTY 发布后应推进 fact_watermark");
                assertEquals(0, mem.candidateRequests().size(), "EMPTY 不得向 Memory 提交空 source_refs 候选");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：一是后台 {@code dream_analyze} 在途时收到前台消息，必须立即撤销后台提交资格并让出推理槽，
     * 取消后的迟到回调不得发布；二是仍有有效事实时若 {@code dream_organize} 返回空 {@code pages}，
     * 必须保留原代与待办，不得伪造 {@code EMPTY}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void yieldsSingleSlotOnForegroundArrivalAndRejectsEmptyPagesWhenValidFactsExist(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            CountDownLatch dreamEntered = new CountDownLatch(1);
            CountDownLatch dreamRelease = new CountDownLatch(1);
            cloud.holdFirstOperation("dream_analyze", dreamEntered, dreamRelease);
            // 重排后持续返回空 pages，直到耗尽本轮纠错次数。
            cloud.setHandler("dream_organize", ignored -> "{\"pages\":[]}");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b3-preempt", 32, 0);
                assertTrue(dreamEntered.await(15, TimeUnit.SECONDS), "满 32 条后应进入 dream_analyze");

                // 在 dream_analyze 阻塞期间投递前台问题，核验前台立即抢占并完成，且最大并发为 1。
                cloud.setClassification("紧急前台查询？", "QUESTION", List.of());
                String fgEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-b3-fg",
                                "2026-12-07T08:10:00Z", "2026-12-07T08:10:01Z", "紧急前台查询？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode fgDone = pollProgress(harness, fgEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(8));
                assertEquals("DONE", fgDone.path("state").asText(),
                        "前台消息应立即取消并抢占在途后台调用、在 60 秒桩挂起窗口内 8 秒完成");
                // 放行被取消的旧回调后，核验被取消的旧代不得提交任何候选，且空 pages 不得伪造 EMPTY。
                String cancelledGenId = cancelledGeneration(tempDir);
                dreamRelease.countDown();
                JsonNode st = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> cloud.callsFor("dream_organize").size() >= 3
                                && "BACKOFF".equals(n.path("worker_state").asText()), Duration.ofSeconds(12));
                assertEquals(3, cloud.callsFor("dream_organize").size());
                assertEquals("BACKOFF", st.path("worker_state").asText());
                assertEquals("ABSENT", st.path("state").asText());
                assertEquals(32, st.get("pending_count").asInt());
                assertEquals(0, st.get("fact_watermark").asInt());
                assertTrue(mem.candidateRequests().isEmpty(), "被取消的旧代 " + cancelledGenId + " 和空页均不得提交候选");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            } finally {
                dreamRelease.countDown();
            }
        }
    }

    /**
     * 严格反例（#7 复验）：后台 {@code dream_analyze} 在桩端挂起 60 秒（远晚于前台 8 秒断言窗口），
     * 投递前台消息后客户端必须真正取消在途后台请求并在 8 秒内完成前台处理，且之后放行的迟到后台结果不得发布。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void cancelsInFlightDreamBefore60sHoldExpiresAndDropsLateResponse(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            CountDownLatch dreamEntered = new CountDownLatch(1);
            CountDownLatch dreamRelease = new CountDownLatch(1);
            // 后台挂起 60 秒，严禁依赖桩自动超时放行；前台必须在 8 秒内完成。
            cloud.holdFirstOperation("dream_analyze", dreamEntered, dreamRelease, 60L);

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b3-strict", 32, 0);
                assertTrue(dreamEntered.await(15, TimeUnit.SECONDS), "满 32 条后应进入 dream_analyze");

                long fgStartNanos = System.nanoTime();
                cloud.setClassification("严格抢占前台查询？", "QUESTION", List.of());
                String fgEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-b3-strict-fg",
                                "2026-12-07T08:15:00Z", "2026-12-07T08:15:01Z", "严格抢占前台查询？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode fgDone = pollProgress(harness, fgEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(8));
                long fgElapsedMs = Duration.ofNanos(System.nanoTime() - fgStartNanos).toMillis();
                assertEquals("DONE", fgDone.path("state").asText(),
                        "前台必须在 60 秒后台挂起期间 8 秒内完成，以证明客户端真正取消了在途后台调用（实测 " + fgElapsedMs + "ms）");
                assertTrue(fgElapsedMs < 8_000L, "前台耗时必须严格小于 8 秒，实际=" + fgElapsedMs + "ms");

                // 前台完成后再放行被取消的旧后台请求，仅断言被取消的旧 generation_id 不得提交任何候选
                // （前台结束后空闲重排产生的新代使用新 generation_id，属正常发布）。
                String cancelledGenId = cancelledGeneration(tempDir);
                dreamRelease.countDown();
                Thread.sleep(500);
                assertFalse(cancelledGenId.isBlank(), "被取消代须在账本中持久标记");
                assertTrue(mem.candidateRequests().stream()
                                .noneMatch(r -> r.body().path("event_id").asText("").contains(cancelledGenId)),
                        "被取消的旧代(" + cancelledGenId + ")迟到回包不得触发任何 /v2/candidates 提交");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            } finally {
                dreamRelease.countDown();
            }
        }
    }

    /** 代号属于宿主，使用只读连接核对被撤销的发布资格，不把代号传给模型。 */
    private static String cancelledGeneration(Path dir) throws java.sql.SQLException {
        var db = dir.resolve("state/alpha.sqlite").toUri();
        try (var connection = java.sql.DriverManager.getConnection("jdbc:sqlite:" + db + "?mode=ro");
             var sql = connection.createStatement();
             var rows = sql.executeQuery("SELECT generation_id FROM wiki_generation "
                     + "WHERE state='ABANDONED' AND detail='PREEMPTED' ORDER BY created_at LIMIT 1")) {
            assertTrue(rows.next(), "前台抢占必须撤销旧代");
            return rows.getString(1);
        }
    }
}
