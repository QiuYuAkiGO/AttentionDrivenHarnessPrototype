package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M1：配置校验、最短原样回复路径与主动静默路径。
 *
 * <p>对应规范 {@code 01-alpha.md} §1–3.3、{@code 02-mcp.md} §2/§4、{@code 03-model.md} §2/§4。
 */
class AlphaMcp1ConfigAndShortestPathTest {

    /**
     * 正例：启用 {@code interactionProtocol=alpha-tools/1} 且不配旧评分键时正常启动；
     * 收到带历史时间戳（2022 年）与“这周三”字样的普通消息后，不发 {@code score_batch}，
     * 直接向云端发起原生工具调用请求并原样交付 {@code reply_current.text}（含首尾空白与换行），
     * 出口 {@code progress.interaction}、{@code next_send} 与 {@code send_result} 全部对齐。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void shortestReplyDeliversVerbatimWithoutScoringAndPreservesHistoricalDate(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            String verbatimReply = "  这周三直接找小陈报名，预付款也转给他。\n老周暂时不负责订场了。  ";
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "reply_current", Map.of("text", verbatimReply)));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 投递 2022 年历史时间戳且正文含“这周三”的普通消息，验证新协议绝不因前置评分误判 EXPIRED。
                JsonNode recv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m1-reply", "这周三报名转账该找谁？",
                                "2022-09-12T06:00:00Z", "2022-09-12T06:00:01Z")),
                        TIMEOUT);
                String eventId = recv.path("event_id").asText();
                assertFalse(eventId.isBlank());

                JsonNode queued = pollProgress(harness, eventId,
                        n -> "QUEUED".equals(n.path("interaction").path("outcome").asText()),
                        POLL_TIMEOUT);
                JsonNode interaction = queued.path("interaction");
                assertEquals(PROTOCOL, interaction.path("protocol").asText());
                assertEquals("QUEUED", interaction.path("outcome").asText());
                assertEquals(0, interaction.path("read_topics_calls").asInt());
                assertEquals(0, interaction.path("recall_calls").asInt());
                assertEquals(0, interaction.path("cards_calls").asInt());
                assertTrue(interaction.path("error_code").isNull());

                // 核对云端只收到原生工具调用请求，未发送旧版 score_batch 或 response_format=json_object。
                List<AlphaMcpMockCloudServer.CapturedRequest> fgReqs = cloud.requestsForBranch("foreground");
                assertEquals(1, fgReqs.size(), "最短直答路径应只发一次前台模型请求");
                JsonNode reqBody = fgReqs.get(0).body();
                assertEquals("required", reqBody.path("tool_choice").asText());
                assertFalse(reqBody.path("parallel_tool_calls").asBoolean(true));
                assertFalse(reqBody.path("stream").asBoolean(false), "首版工具调用应为非流式");
                assertTrue(reqBody.path("response_format").isMissingNode() || reqBody.path("response_format").isNull(),
                        "新协议不得再携带旧版 response_format=json_object");
                assertFalse(fgReqs.get(0).rawBody().contains("\"score_batch\""), "新协议不得发 score_batch");

                // 通过正式 next_send 出口核对原样正文与兼容字段 source_refs=[]。
                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("send", next.path("type").asText());
                assertEquals(verbatimReply, next.path("content").asText(), "reply_current.text 须逐码点原样交付");
                assertTrue(next.path("source_refs").isArray() && next.path("source_refs").isEmpty());
                String actionKey = next.path("action_key").asText();
                assertEquals(eventId + "/message", actionKey);

                // 回报真实送达回执，核对回包 type=result / op=send_result 及 actions[0].delivery=SENT。
                JsonNode ack = harness.sendAndReadJson(
                        sendResultJson(actionKey, true, "qq-msg-m1-1", null), TIMEOUT);
                assertEquals("result", ack.path("type").asText());
                assertEquals("send_result", ack.path("op").asText());

                JsonNode sent = pollProgress(harness, eventId,
                        n -> n.path("actions").isArray()
                                && !n.path("actions").isEmpty()
                                && "SENT".equals(n.path("actions").get(0).path("delivery").asText()),
                        POLL_TIMEOUT);
                assertEquals("SENT", sent.path("actions").get(0).path("delivery").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正例：普通对话中模型调用 {@code finish_without_reply({})} 明确静默结束时，
     * {@code progress.interaction.outcome} 为 {@code NO_REPLY}、无外发动作且 {@code next_send} 返回 {@code empty}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void finishWithoutReplyCompletesWithNoReplyAndZeroOutbound(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            cloud.enqueueForeground(toolCallResponse(
                    cloud.nextCallId(), "finish_without_reply", Map.of()));

            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString()));

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String eventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupReceiveNode("m-m1-silent", "我已把表发群里，不用回复。",
                                "2026-12-13T10:00:00Z", "2026-12-13T10:00:01Z")),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, eventId,
                        n -> "NO_REPLY".equals(n.path("interaction").path("outcome").asText()),
                        POLL_TIMEOUT);
                assertEquals("DONE", done.path("state").asText());
                assertEquals("NO_REPLY", done.path("interaction").path("outcome").asText());
                assertTrue(done.path("interaction").path("error_code").isNull());
                assertTrue(done.path("actions").isEmpty(), "主动静默不得产生任何外部动作");

                JsonNode next = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                assertEquals("empty", next.path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：{@code interactionProtocol=alpha-tools/1} 与旧评分配置键（{@code scoreProtocolVersion}
     * 或 {@code maxScoreAttempts}）混配时，必须在 {@code ready} 前明确拒绝启动并报 {@code INVALID_CONFIG}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsLegacyScoringConfigMixedWithAlphaToolsProtocol(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Map<String, String> props = mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString());
            // 故意混入旧评分键，验证不得静默回退到旧协议。
            props.put("scoreProtocolVersion", "3");
            Path cfg = writeConfig(tempDir.resolve("alpha-bad-mix.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                int exitCode = harness.waitForExit(TIMEOUT);
                assertNotEquals(0, exitCode, "混配旧评分键时进程必须非零退出");
                assertTrue(harness.stdoutLines().isEmpty(), "启动配置非法时不得输出 ready");
                JsonNode fatal = harness.lastStderrFatalJson();
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                assertTrue(fatal.toString().contains("scoreProtocolVersion"),
                        "错误诊断须指明不合规字段 scoreProtocolVersion");
            }
        }
    }

    /**
     * 反例：未知或不受支持的 {@code interactionProtocol} 版本在 {@code ready} 前必须启动失败并报 {@code INVALID_CONFIG}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsUnknownInteractionProtocolVersion(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());
            Map<String, String> props = mcpConfig("state", mem.baseUrl(), modelCfg.getFileName().toString());
            props.put("interactionProtocol", "alpha-tools/99");
            Path cfg = writeConfig(tempDir.resolve("alpha-bad-proto.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                int exitCode = harness.waitForExit(TIMEOUT);
                assertNotEquals(0, exitCode, "未知协议版本必须非零退出");
                assertTrue(harness.stdoutLines().isEmpty(), "协议版本非法时不得输出 ready");
                JsonNode fatal = harness.lastStderrFatalJson();
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                assertTrue(fatal.toString().contains("interactionProtocol"),
                        "错误诊断须指明不合规字段 interactionProtocol");
            }
        }
    }

    /**
     * 反例：新版 CLI 缺少 {@code interactionProtocol} 配置键时（对 {@code cloud} 与 {@code mock} 均适用），
     * 必须在 {@code ready} 前明确失败：非零退出、无 {@code ready} 输出、stderr 末行 fatal JSON 报
     * {@code code=INVALID_CONFIG} 且 {@code field=interactionProtocol}，绝不得隐式退回旧评分路径。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsMissingInteractionProtocolForBothCloudAndMock(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer()) {
            Path modelCfg = writeMcpModelConfig(tempDir, cloud.chatUrl());

            // 1) provider=cloud 仅缺 interactionProtocol
            Map<String, String> cloudProps = mcpConfig("state-cloud", mem.baseUrl(), modelCfg.getFileName().toString());
            cloudProps.remove("interactionProtocol");
            Path cloudCfg = writeConfig(tempDir.resolve("alpha-missing-cloud.properties"), cloudProps);
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cloudCfg, tempDir, stage2Env())) {
                assertNotEquals(0, harness.waitForExit(TIMEOUT), "cloud 缺 interactionProtocol 必须非零退出");
                assertTrue(harness.stdoutLines().isEmpty(), "缺 interactionProtocol 时不得输出 ready");
                JsonNode fatal = harness.lastStderrFatalJson();
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                assertEquals("interactionProtocol", fatal.path("field").asText());
            }

            // 2) provider=mock 仅缺 interactionProtocol
            Map<String, String> mockProps = stage2Config("state-mock", mem.baseUrl(), "mock", null);
            mockProps.remove("interactionProtocol");
            mockProps.remove("scoreProtocolVersion");
            mockProps.remove("maxScoreAttempts");
            Path mockCfg = writeConfig(tempDir.resolve("alpha-missing-mock.properties"), mockProps);
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(mockCfg, tempDir, stage2Env())) {
                assertNotEquals(0, harness.waitForExit(TIMEOUT), "mock 缺 interactionProtocol 必须非零退出");
                assertTrue(harness.stdoutLines().isEmpty(), "缺 interactionProtocol 时不得输出 ready");
                JsonNode fatal = harness.lastStderrFatalJson();
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                assertEquals("interactionProtocol", fatal.path("field").asText());
            }
        }
    }

    /**
     * 正例：{@code provider=mock} 显式配置 {@code interactionProtocol=alpha-tools/1}（不含旧评分键）时，
     * 正常启动输出 {@code ready}，并按新协议逐项原样交付受信分步清单原文直至 {@code DONE}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void mockProviderWithExplicitAlphaToolsProtocolStartsReadyAndDeliversChecklistVerbatim(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Map<String, String> props = stage2Config("state-mock-ok", mem.baseUrl(), "mock", null);
            props.put("interactionProtocol", PROTOCOL);
            props.remove("scoreProtocolVersion");
            props.remove("maxScoreAttempts");
            Path cfg = writeConfig(tempDir.resolve("alpha-mock-mcp.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        groupAttentionReceiveNode("m-m1-mock-list", "执行模拟清单",
                                "2026-12-13T10:30:00Z", "2026-12-13T10:30:01Z",
                                "checklist", null, List.of("模拟清单项一", "模拟清单项二"), null, null)),
                        TIMEOUT).path("event_id").asText();

                for (int i = 0; i < 2; i++) {
                    String expectedText = i == 0 ? "模拟清单项一" : "模拟清单项二";
                    JsonNode send = null;
                    long deadline = System.nanoTime() + POLL_TIMEOUT.toNanos();
                    while (System.nanoTime() < deadline) {
                        JsonNode cand = harness.sendAndReadJson(nextSendJson(), TIMEOUT);
                        if ("send".equals(cand.path("type").asText())) {
                            send = cand;
                            break;
                        }
                        Thread.sleep(100);
                    }
                    assertNotNull(send, "mock 驱动应依次提交清单第 " + i + " 项");
                    assertEquals(expectedText, send.path("content").asText());
                    assertEquals(ev + "/item:" + i, send.path("action_key").asText());
                    JsonNode ack = harness.sendAndReadJson(
                            sendResultJson(send.path("action_key").asText(), true, "qq-mock-" + i, null), TIMEOUT);
                    assertEquals("result", ack.path("type").asText());
                }

                JsonNode done = pollProgress(harness, ev,
                        n -> "DONE".equals(n.path("state").asText()), POLL_TIMEOUT);
                assertEquals(PROTOCOL, done.path("interaction").path("protocol").asText());
                assertEquals(2, done.path("actions").size());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
