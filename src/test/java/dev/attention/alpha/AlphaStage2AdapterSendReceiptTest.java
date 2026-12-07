package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 9：SessionAdapter 出站拉取（next_send）、幂等送达回执（send_result）与冲突隔离。
 */
class AlphaStage2AdapterSendReceiptTest {

    /**
     * 正例：next_send 拉取待发动作且不重复派发，send_result SUCCESS 幂等确认 SENT 并透出 message_id。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void pullsOnceViaNextSendAndRecordsIdempotentSentReceipt(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-send-1",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "测试渠道发送回执", null)),
                        TIMEOUT).path("event_id").asText();

                pollProgress(harness, eventId, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", send.path("type").asText());
                String actionKey = send.path("action_key").asText();
                assertEquals(groupConversationId(ALLOWED_GROUP_ID), send.path("conversation_id").asText());
                assertFalse(send.path("content").asText().isBlank());
                assertTrue(send.path("source_refs").isArray());

                // 已拉取的在途动作不得被第二次 next_send 重复取出。
                assertEquals("empty", harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText());

                // 回交 SUCCESS 后应返回 SENT 与渠道 message_id，且重复提交同一回执保持幂等。
                String okReceipt = sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "SUCCESS", "qq-msg-1001", null);
                JsonNode r1 = harness.sendAndReadJson(okReceipt, TIMEOUT);
                assertEquals("result", r1.path("type").asText());
                assertEquals("send_result", r1.path("op").asText());
                assertEquals(actionKey, r1.path("action_key").asText());
                assertEquals("SENT", r1.path("delivery").asText());
                assertEquals("qq-msg-1001", r1.path("message_id").asText());

                JsonNode r2 = harness.sendAndReadJson(okReceipt, TIMEOUT);
                assertEquals("SENT", r2.path("delivery").asText());
                assertEquals("qq-msg-1001", r2.path("message_id").asText());

                JsonNode prog = harness.sendAndReadJson(progressJson(eventId), TIMEOUT);
                assertEquals("SENT", prog.path("actions").get(0).path("delivery").asText());
                assertEquals("qq-msg-1001", prog.path("actions").get(0).path("message_id").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：已确认 SENT 后回交矛盾 REJECTED 报 DELIVERY_CONFLICT 且保留原记录，非白名单回执直接 ignored。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void reportsDeliveryConflictOnContradictoryResultAndIgnoresOutOfScopeReceipt(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-send-2",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "冲突回执测试", null)),
                        TIMEOUT).path("event_id").asText();

                pollProgress(harness, eventId, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                String actionKey = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("action_key").asText();
                assertEquals("SENT", harness.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "SUCCESS", "qq-msg-2001", null),
                        TIMEOUT).path("delivery").asText());

                // 已确认 SENT 后再收到 REJECTED，须报 DELIVERY_CONFLICT 且不覆盖原 SENT 记录。
                JsonNode conflict = harness.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "REJECTED", null, "SEND_DENIED"), TIMEOUT);
                assertEquals("DELIVERY_CONFLICT", conflict.path("code").asText());

                // UNKNOWN 也不得回退已确认的 SENT 状态。
                harness.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, actionKey, "UNKNOWN", null, null), TIMEOUT);
                JsonNode prog = harness.sendAndReadJson(progressJson(eventId), TIMEOUT);
                assertEquals("SENT", prog.path("actions").get(0).path("delivery").asText());
                assertEquals("qq-msg-2001", prog.path("actions").get(0).path("message_id").asText());

                // 白名单外群号的回执直接 ignored；白名单内不存在的动作键返回 NOT_FOUND。
                JsonNode ignored = harness.sendAndReadJson(
                        sendResultJson("group", "999999999", actionKey, "SUCCESS", "qq-x", null), TIMEOUT);
                assertEquals("ignored", ignored.path("type").asText());
                assertEquals("OUT_OF_SCOPE", ignored.path("code").asText());

                JsonNode missing = harness.sendAndReadJson(
                        sendResultJson("group", ALLOWED_GROUP_ID, "msg:" + "0".repeat(64) + "/message", "SUCCESS", "qq-y", null),
                        TIMEOUT);
                assertEquals("NOT_FOUND", missing.path("delivery").asText(missing.path("state").asText()));

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
