package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 6：已到点加急立即撤销当前调用并优先完成，以及过期/未到点时间边界约束。
 */
class AlphaStage2CriticalAndTimeBoundaryTest {

    /**
     * 正例：普通任务执行在途时收到已到点显式加急事件，旧调用被撤销且加急事件优先完成并出队交付。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void preemptsInFlightNormalExecutionImmediatelyForEligibleCriticalEvent(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            CountDownLatch entered = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            cloud.enqueueForeground(req -> {
                entered.countDown();
                try { release.await(15, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return AlphaMcpMockCloudServer.toolCallResponse(
                        cloud.nextCallId(), "reply_current", Map.of("text", "迟到的普通回复"));
            });
            cloud.setBranchFallback("foreground", req -> AlphaMcpMockCloudServer.toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "优先回复")));

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode norm = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-norm-hold",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "普通执行中任务", null);
                harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(norm), TIMEOUT);
                assertTrue(entered.await(10, TimeUnit.SECONDS), "普通任务应已进入在途模型调用");

                // 在普通执行仍阻塞时投递显式 isCritical=true 的已到点加急事件。
                ObjectNode crit = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-crit-now",
                        "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "立即加急事件", null);
                ObjectNode att = crit.putObject("attention");
                att.put("type", "task");
                att.put("isCritical", true);
                String critEventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(crit), TIMEOUT)
                        .path("event_id").asText();

                JsonNode critDone = pollProgress(harness, critEventId,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                assertEquals("DONE", critDone.path("state").asText());

                // 首个可拉取的出站动作应属于加急事件，旧在途调用不得抢先提交。
                JsonNode firstSend = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", firstSend.path("type").asText());
                assertEquals("优先回复", firstSend.path("content").asText());
                assertTrue(firstSend.path("action_key").asText().startsWith(critEventId));

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            } finally {
                release.countDown();
            }
        }
    }

    /**
     * 反例：已过 expires 的加急任务直接进入 EXPIRED 且不派发；未到 notBefore 的加急提醒不得提前执行。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void expiresPastDeadlineCriticalTaskAndHoldsFutureNotBeforeReminder(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode expired = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-exp-1",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "已过期加急任务", null);
                ObjectNode expAtt = expired.putObject("attention");
                expAtt.put("type", "task");
                expAtt.put("isCritical", true);
                expAtt.putObject("times").put("expires", "2020-01-01T00:00:00Z");
                String expEventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(expired), TIMEOUT)
                        .path("event_id").asText();

                JsonNode expProg = pollProgress(harness, expEventId,
                        n -> "EXPIRED".equals(n.path("state").asText()), Duration.ofSeconds(8));
                assertEquals("EXPIRED", expProg.path("state").asText());
                assertEquals(0, expProg.path("committed_count").asInt());

                ObjectNode future = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-fut-1",
                        "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "未到点预约加急", null);
                ObjectNode futAtt = future.putObject("attention");
                futAtt.put("type", "reminder");
                futAtt.put("isCritical", true);
                futAtt.putObject("times").put("notBefore", "2099-01-01T00:00:00Z");
                String futEventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(future), TIMEOUT)
                        .path("event_id").asText();

                Thread.sleep(600);
                JsonNode futProg = harness.sendAndReadJson(progressJson(futEventId), TIMEOUT);
                assertNotEquals("DONE", futProg.path("state").asText(), "未到 notBefore 的加急提醒不得提前执行");
                assertEquals(0, futProg.path("committed_count").asInt());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
