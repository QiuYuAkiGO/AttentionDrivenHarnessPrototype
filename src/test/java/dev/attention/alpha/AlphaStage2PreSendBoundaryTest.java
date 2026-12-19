package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约第 4、8、9 节（#ai-memory-harness:#10）：证据资格截止于入队、出队直接交付不回查 Memory，
 * 以及在途 {@code ATTEMPTED} 跨重启不重发且在原 10 秒期限内仍接收适配器自然回执。
 */
class AlphaStage2PreSendBoundaryTest {

    /**
     * 正例：动作已 {@code QUEUED} 后原作者撤权，出队 {@code next_send} 须直接按原样交付冻结正文且不请求 Memory；
     * 撤权仅作用于后续新答复。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void deliversQueuedActionDirectlyWithoutMemoryRecheckAndAppliesRevokeToNextReply(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String srcRec = AlphaMcpTestSupport.privateFact(harness, cloud,
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-direct-src",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "入队前有效原文DELTA", null));
                String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
                String grantId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("cmd-dir-1", srcRec, 1L, targetGroup, "CITE", "先授权", "2026-12-07T04:00:05Z")),
                        TIMEOUT).path("grant_id").asText();

                AlphaMcpTestSupport.readThenReply(cloud, "入队前有效原文DELTA");
                ObjectNode ask1 = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-direct-ask1",
                        "2026-12-07T04:00:10Z", "2026-12-07T04:00:11Z", "引用后入队", null);
                putSourceRefs(ask1, List.of(Map.entry(srcRec, 1L)));
                String ask1EventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(ask1), TIMEOUT)
                        .path("event_id").asText();

                // 等待模型回复已入队。
                JsonNode queued = pollProgress(harness, ask1EventId,
                        n -> n.path("actions").size() >= 1
                                && "QUEUED".equals(n.path("actions").get(0).path("delivery").asText()),
                        Duration.ofSeconds(12));
                assertEquals("QUEUED", queued.path("actions").path(0).path("delivery").asText(), queued::toString);

                // 入队后再撤销授权，随后清空 Memory 读请求计数以核验出队不回查 Memory。
                assertEquals("DURABLE", harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        revokeNode("cmd-dir-2", grantId, "入队后撤权")), TIMEOUT).path("state").asText());
                mem.clearRequestLogs();

                JsonNode next = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", next.path("type").asText(), "已入队动作出队时须直接交付");
                assertTrue(next.path("content").asText().contains("入队前有效原文DELTA"));
                assertTrue(mem.readRequests().isEmpty(), "出队交付时不得再向 Memory 发起 /v2/read 复核");

                // 确认撤权作用于后续新答复：新提问不得再把已撤权原文送入模型。
                AlphaMcpTestSupport.readThenReply(cloud, "入队前有效原文DELTA");
                ObjectNode ask2 = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-direct-ask2",
                        "2026-12-07T04:00:20Z", "2026-12-07T04:00:21Z", "撤权后的新提问", null);
                putSourceRefs(ask2, List.of(Map.entry(srcRec, 1L)));
                String ask2EventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(ask2), TIMEOUT)
                        .path("event_id").asText();
                JsonNode done2 = pollProgress(harness, ask2EventId,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done2.path("state").asText());
                JsonNode next2 = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", next2.path("type").asText());
                assertFalse(next2.path("content").asText().contains("入队前有效原文DELTA"),
                        "撤权后产生的新答复不得再包含已撤权原文");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：已通过 {@code next_send} 落账 {@code ATTEMPTED} 但在回交 {@code send_result} 前重启，
     * 重启后不得重复拉出该动作；在原 10 秒期限内仍保持 {@code ATTEMPTED} 并仅接收适配器自然回执。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void doesNotResendAttemptedActionAfterRestartAndAcceptsReceiptWithinOriginalDeadline(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            String eventId;
            String actionKey;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                eventId = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-att-1",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "在途退出测试", null)),
                        TIMEOUT).path("event_id").asText();

                pollProgress(run1, eventId, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                JsonNode sent = run1.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", sent.path("type").asText());
                actionKey = sent.path("action_key").asText();

                // 刻意不发送 send_result 即关闭进程，模拟交付后短暂重启（仍在原 10 秒窗口内）。
                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                // 重启后同一在途逻辑键不得再次被 next_send 拉出。
                assertEquals("empty", run2.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText());
                JsonNode prog = run2.sendAndReadJson(progressJson(eventId), TIMEOUT);
                assertEquals("ATTEMPTED", prog.path("actions").get(0).path("delivery").asText(),
                        "仍在原 10 秒期限内时应保持 ATTEMPTED 而非停在未知态");

                // 原期限内收到适配器的自然 SUCCESS 回执即可结算为 SENT。
                JsonNode receipt = run2.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "SUCCESS", "qq-restart-ok", null),
                        TIMEOUT);
                assertEquals("SENT", receipt.path("delivery").asText());
                assertEquals("qq-restart-ok", receipt.path("message_id").asText());

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }
}
