package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 5：全局单推理槽、score_batch/execute 共享前缀与 30 秒普通抢占冷却。
 */
class AlphaStage2SerialSingleSlotTest {

    /**
     * 正例：并发入站多条消息时全局在途模型调用数严格不超过 1，且同一现场的评分与执行共享前缀消息。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void enforcesSingleInFlightModelSlotAndSharedPrefixBetweenScoreAndExecute(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            cloud.setResponseDelayMs(150);
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String ev1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-slot-1",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "串行任务一", null)),
                        TIMEOUT).path("event_id").asText();
                String ev2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-slot-2",
                                "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "串行任务二", null)),
                        TIMEOUT).path("event_id").asText();

                assertEquals("DONE", pollProgress(harness, ev1,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(15)).path("state").asText());
                assertEquals("DONE", pollProgress(harness, ev2,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(15)).path("state").asText());

                // 全局最多一个有效客户端模型调用。
                assertEquals(1, cloud.maxConcurrentCalls(), "全局单推理槽约束要求最大并发调用数必须为 1");

                // 首次 score_batch 与紧随其后的 execute 在同一冻结现场应共享完全一致的前缀消息。
                var scoreCall = cloud.calls().stream().filter(c -> "score_batch".equals(c.operation())).findFirst();
                var execCall = cloud.calls().stream().filter(c -> "execute".equals(c.operation())).findFirst();
                assertTrue(scoreCall.isPresent() && execCall.isPresent(), "应同时观测到 score_batch 与 execute 调用");
                assertFalse(scoreCall.get().prefix().isEmpty());
                assertEquals(scoreCall.get().prefix(), execCall.get().prefix(), "同一冻结现场的评分与执行前缀必须一致");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：首次普通抢占生效后进入 30 秒单调冷却，冷却期内更高分的普通事件不得再次抢占当前焦点。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void blocksSecondNormalPreemptionDuring30SecondCooldown(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            cloud.setResponseDelayMs(250);
            String conv = groupConversationId(ALLOWED_GROUP_ID);
            String evBase = MockMemoryV2Server.computeEventId(conv, "m-cd-base");
            String evPreempt1 = MockMemoryV2Server.computeEventId(conv, "m-cd-p1");
            String evPreempt2 = MockMemoryV2Server.computeEventId(conv, "m-cd-p2");
            cloud.setScore(evBase, 30);
            cloud.setScore(evPreempt1, 80);
            cloud.setScore(evPreempt2, 99);

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode base = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-cd-base",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "基础清单", null);
                ObjectNode baseAtt = base.putObject("attention");
                baseAtt.put("type", "checklist");
                baseAtt.putArray("items").add("步1").add("步2").add("步3");
                harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(base), TIMEOUT);

                // 投递首个高分清单，触发首次普通抢占（无需等待）并开启 30 秒冷却。
                ObjectNode p1 = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-cd-p1",
                        "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "首次抢占清单", null);
                ObjectNode p1Att = p1.putObject("attention");
                p1Att.put("type", "checklist");
                p1Att.putArray("items").add("急1").add("急2");
                harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(p1), TIMEOUT);

                // 等待 p1 拿到焦点并提交首步后，在冷却期内投递更高分普通任务 p2。
                pollProgress(harness, evPreempt1,
                        n -> n.path("committed_count").asInt(0) >= 1, Duration.ofSeconds(10));
                ObjectNode p2 = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-cd-p2",
                        "2026-12-07T04:00:04Z", "2026-12-07T04:00:05Z", "冷却期内普通高分", null);
                harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(p2), TIMEOUT);

                // 冷却期内 p1 应自然完成全部两步，不得被普通任务 p2 中途暂停。
                JsonNode p1Done = pollProgress(harness, evPreempt1,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                assertEquals("DONE", p1Done.path("state").asText());
                assertEquals(2, p1Done.path("committed_count").asInt());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
