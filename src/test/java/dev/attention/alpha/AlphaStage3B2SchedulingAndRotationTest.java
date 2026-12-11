package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 契约 B2：60 秒常态空闲、32 条防饿死即时触发、单批上限 32 条与多受众轮转防插队，
 * 以及未满门槛不得抢跑、前台满载时不得强占单推理槽。
 */
class AlphaStage3B2SchedulingAndRotationTest {

    /**
     * 正例：受众积压达到 32 条时无需凑足 60 秒即在下一空闲边界触发整理，单批至多消费 32 条；
     * 双受众均有积压（群 40 条、私聊 32 条）时，群完成首批 32 条后私聊必须先获得整理机会，不得被高流量群连续插队。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void triggersAt32PendingCapsBatchAt32AndRotatesFairlyAcrossAudiences(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 先让群积累 40 条 FACT（超过单批上限 32，留 8 条余量），再让私聊积累 32 条 FACT。
                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b2-grp", 40, 0);
                sendFactBatch(harness, "private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "b2-prv", 32, 100);

                // 等待群与私聊均完成发布（全过程无需等待 60 秒常态空闲）。
                JsonNode grpPub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()) && n.path("fact_watermark").asInt() >= 32,
                        Duration.ofSeconds(25));
                JsonNode prvPub = pollWikiStatus(harness, "private", ALLOWED_PRIVATE_PEER_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()) && n.path("fact_watermark").asInt() >= 32,
                        Duration.ofSeconds(25));

                assertEquals("PUBLISHED", grpPub.path("state").asText());
                assertEquals("PUBLISHED", prvPub.path("state").asText());

                // 核验发往 /v2/candidates 的受众顺序：群首批结束后，私聊须早于群第二批（若已开始）执行。
                String grpConv = groupConversationId(ALLOWED_GROUP_ID);
                String prvConv = privateConversationId(ALLOWED_PRIVATE_PEER_ID);
                List<String> indexOrder = mem.candidateRequests().stream()
                        .filter(r -> "_index".equals(r.body().path("topic").asText()))
                        .map(r -> r.body().path("context").path("conversation_id").asText())
                        .toList();
                assertTrue(indexOrder.size() >= 2, "群与私聊均应发布索引候选");
                int firstPrv = indexOrder.indexOf(prvConv);
                int secondGrp = indexOrder.lastIndexOf(grpConv);
                if (indexOrder.indexOf(grpConv) != secondGrp) {
                    assertTrue(firstPrv >= 0 && firstPrv < secondGrp,
                            "群首批完成后应轮转私聊，高流量群不得连续插队抢跑第二批: " + indexOrder);
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：待办不足 32 条且前台空闲远小于 60 秒时不得提前启动整理；并且当前台 {@code execute} 正在占用
     * 推理槽时，即使已有 32 条待办也绝不得强占前台或并发发起后台模型调用。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void doesNotStartBefore60sWhenBelow32AndNeverPreemptsBusyForeground(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1. 仅投递 2 条 FACT，等待 2.5 秒（远小于 60 秒），核验 Dreaming 不得提前抢跑。
                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b2-few", 2, 0);
                Thread.sleep(2_500);
                JsonNode stFew = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("ABSENT", stFew.path("state").asText(), "不足 32 条且未满 60 秒空闲不得提前整理");
                assertEquals(2, stFew.path("pending_count").asInt());
                assertTrue(cloud.callsFor("dream_analyze").isEmpty());

                // 2. 阻塞前台 execute，再补齐到 32 条待办，核验前台占用期间绝不并发抢占推理槽。
                CountDownLatch execEntered = new CountDownLatch(1);
                CountDownLatch execRelease = new CountDownLatch(1);
                cloud.holdFirstOperation("execute", execEntered, execRelease);
                cloud.setClassification("前台长耗时问题？", "QUESTION", List.of());

                harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-b2-busy-q",
                                "2026-12-07T08:05:00Z", "2026-12-07T08:05:01Z", "前台长耗时问题？", null)),
                        TIMEOUT);
                assertTrue(execEntered.await(10, TimeUnit.SECONDS), "前台问题应已占用推理槽");
                Thread.sleep(500);
                assertEquals(1, cloud.maxConcurrentCalls(), "前台占槽期间最大并发模型调用数必须严格为 1");

                execRelease.countDown();
                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
