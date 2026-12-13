package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M3：单调用硬规则、有界纠正（上限 3 次）、端点故障即停与渠道 10 秒发送超时。
 *
 * <p>对应规范 {@code 01-alpha.md} 场景 6、{@code 03-model.md} §2.2 & §5、{@code 04-prompts.md} §6。
 */
class AlphaMcp3ModelOutputAndBudgetTest {

    /**
     * 正例：模型首轮返回非法纯文本或并行多调用时，驱动拒绝执行并以 {@code role="user"} 追加诊断纠错；
     * 模型在限额内纠正为合法单个 {@code reply_current} 后正常入队送达。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void boundedRepairRecoversFromPlainTextAndParallelToolCalls(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 第 1 次：纯文本无工具调用；第 2 次：并行双结束调用；第 3 次：合法单个 reply_current。
            cloud.enqueueForeground(plainTextResponse("直接说中文不调工具"));
            cloud.enqueueForeground(req -> {
                assertEquals("user", req.lastMessage().path("role").asText(), "无合法调用 ID 时须以 user 角色追加诊断");
                return parallelToolCallsResponse(
                        cloud.nextCallId(), "reply_current", Map.of("text", "不应执行"),
                        cloud.nextCallId(), "finish_without_reply", Map.of());
            });
            cloud.enqueueForeground(req -> {
                assertEquals("user", req.lastMessage().path("role").asText());
                return toolCallResponse(cloud.nextCallId(), "reply_current",
                        Map.of("text", "纠正后的唯一合法回复"));
            });

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m3-repair", "在吗？",
                                "2026-12-13T10:10:00Z", "2026-12-13T10:10:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode queued = pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertTrue(queued.path("interaction").path("error_code").isNull());

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("纠正后的唯一合法回复", next.path("content").asText());
                assertEquals(3, cloud.requestsForBranch("foreground").size(), "同一决策点 2 次纠正+第 3 次成功");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：同一决策点连续 3 次输出非法外壳（纯文本、混合正文与调用、非法 JSON 参数）耗尽纠错上限后，
     * 步骤标记 {@code FAILED} 且 {@code error_code=MODEL_OUTPUT_INVALID}，绝不把自由文本发给用户，
     * 且实例继续正常处理后续消息。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void threeInvalidOutputsFailStepWithModelOutputInvalidAndKeepInstanceAlive(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            // 第一条消息连续 3 次非法外壳。
            cloud.enqueueForeground(plainTextResponse("第1次纯文本"));
            cloud.enqueueForeground(toolCallRawArgumentsResponse(
                    cloud.nextCallId(), "reply_current", "{\"text\":\"带正文的非法混合\"}", "夹带自由正文", 0L));
            cloud.enqueueForeground(toolCallRawArgumentsResponse(
                    cloud.nextCallId(), "reply_current", "{not-valid-json", null, 0L));
            // 第二条消息合法回复，验证实例不会因前一条失败而卡死。
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "下一条消息正常回复")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String badEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m3-fail", "触发三次非法输出",
                                "2026-12-13T10:15:00Z", "2026-12-13T10:15:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode failed = pollProgress(harness, badEv,
                        n -> "FAILED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals("MODEL_OUTPUT_INVALID", failed.path("interaction").path("error_code").asText());
                assertTrue(failed.path("actions").isEmpty(), "非法输出绝不得入队或外发");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                String okEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m3-next", "验证实例存活",
                                "2026-12-13T10:16:00Z", "2026-12-13T10:16:01Z")),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, okEv,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals("下一条消息正常回复",
                        harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("content").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：模型端点返回 HTTP 402（额度不足）或 401（认证拒绝）时，立即停止自动重试并报
     * {@code MODEL_UNAVAILABLE}，绝不伪装成 {@code NO_REPLY}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void endpointAuthOrBillingRejectionStopsRetryWithModelUnavailable(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(httpErrorResponse(402, "Insufficient Balance"));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m3-402", "测试 402 停试",
                                "2026-12-13T10:20:00Z", "2026-12-13T10:20:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode failed = pollProgress(harness, eventId,
                        n -> "FAILED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);
                assertEquals("MODEL_UNAVAILABLE", failed.path("interaction").path("error_code").asText());
                assertEquals(1, cloud.requestsForBranch("foreground").size(), "HTTP 402 必须停止自动重试");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：{@code reply_current} 入队并由适配器 {@code next_send} 取出后超过 10 秒无有效 {@code send_result}，
     * 必须独立按原渠道超时规则将 {@code actions[0].delivery} 标为 {@code FAILED}、{@code channel_code=SEND_TIMEOUT}，
     * 且不再重复投递。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void adapterSendTimeoutAfterTenSecondsMarksFailedWithoutRedelivery(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", "等待适配器回执超时测试")));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m3-timeout", "测 10 秒回执超时",
                                "2026-12-13T10:25:00Z", "2026-12-13T10:25:01Z")),
                        TIMEOUT).path("event_id").asText();

                pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()), POLL_TIMEOUT);

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("send", next.path("type").asText());

                // 故意不回报 send_result，等待超过 10 秒后核对 SEND_TIMEOUT 且不再二次投递。
                JsonNode timedOut = pollProgress(harness, eventId,
                        n -> n.path("actions").isArray()
                                && !n.path("actions").isEmpty()
                                && "FAILED".equals(n.path("actions").get(0).path("delivery").asText()),
                        Duration.ofSeconds(15));
                JsonNode action0 = timedOut.path("actions").get(0);
                assertEquals("FAILED", action0.path("delivery").asText());
                assertEquals("SEND_TIMEOUT", action0.path("channel_code").asText());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson(), TIMEOUT).path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
