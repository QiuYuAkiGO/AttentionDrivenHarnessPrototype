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
 * 阶段二契约功能 8：发送前最终证据复核（撤权拦住旧正文）与在途 ATTEMPTED 重启不重发边界。
 */
class AlphaStage2PreSendBoundaryTest {

    /**
     * 正例：动作已 QUEUED 尚未发出前原作者撤权，发送前最终复核必须拦住已失效旧正文，不得将其外发。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void blocksStaleQueuedContentWhenCitedGrantIsRevokedBeforeNextSend(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String srcRec = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-hold-src",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "撤权前旧机密DELTA", null)),
                        TIMEOUT).path("record_id").asText();
                String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
                String grantId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("cmd-hd-1", srcRec, 1L, targetGroup, "CITE", "先授权", "2026-12-07T04:00:05Z")),
                        TIMEOUT).path("grant_id").asText();

                ObjectNode ask = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-hold-ask",
                        "2026-12-07T04:00:10Z", "2026-12-07T04:00:11Z", "引用后待发", null);
                putSourceRefs(ask, List.of(Map.entry(srcRec, 1L)));
                String askEventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(ask), TIMEOUT)
                        .path("event_id").asText();

                // 等待动作进入 QUEUED，但刻意暂不拉取 next_send。
                JsonNode queued = pollProgress(harness, askEventId,
                        n -> n.path("actions").size() >= 1
                                && "QUEUED".equals(n.path("actions").get(0).path("delivery").asText()),
                        Duration.ofSeconds(12));
                assertEquals("QUEUED", queued.path("actions").get(0).path("delivery").asText());

                // 在真正交付前撤销授权。
                assertEquals("DURABLE", harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        revokeNode("cmd-hd-2", grantId, "发前撤权")), TIMEOUT).path("state").asText());

                // 拉取 next_send 时，旧机密正文与已撤权引文绝不得被外发。
                JsonNode next = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                if ("send".equals(next.path("type").asText())) {
                    assertFalse(next.path("content").asText().contains("撤权前旧机密DELTA"));
                    assertFalse(next.path("source_refs").toString().contains(srcRec));
                } else {
                    assertEquals("empty", next.path("type").asText());
                    JsonNode after = harness.sendAndReadJson(progressJson(askEventId), TIMEOUT);
                    assertEquals("WITHHELD", after.path("actions").get(0).path("delivery").asText());
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：已通过 next_send 落账 ATTEMPTED 但在回交 send_result 前重启，重启后不得重复外发该动作。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void doesNotResendAttemptedActionAfterRestartWithoutSendResult(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            String eventId;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                eventId = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-att-1",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "在途退出测试", null)),
                        TIMEOUT).path("event_id").asText();

                pollProgress(run1, eventId, n -> n.path("actions").size() >= 1, Duration.ofSeconds(10));
                JsonNode sent = run1.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", sent.path("type").asText());

                // 刻意不发送 send_result 即关闭进程，模拟跨渠道窗口内退出。
                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                // 重启后同一在途逻辑键不得再次被 next_send 拉出。
                assertEquals("empty", run2.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText());
                JsonNode prog = run2.sendAndReadJson(progressJson(eventId), TIMEOUT);
                String delivery = prog.path("actions").get(0).path("delivery").asText();
                assertTrue("ATTEMPTED".equals(delivery) || "UNCERTAIN".equals(delivery),
                        "未核实渠道结果时不得标为 SENT 或重入队列，实际为: " + delivery);
                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }
}
