package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3ATestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3A 补充 HTTP 契约（#7 无代理直连 DeepSeek）：核验 {@code select_topics}、{@code assess_coverage} 与
 * {@code execute} 在启用 {@code response_format.type="json_object"} 时，实际 {@code system}/{@code user}
 * 消息必含字面量 {@code JSON}，以及上游按 DeepSeek 规则返回 400 时不得伪造 {@code KNOWN} 或误发答复。
 */
class AlphaStage3A7JsonModePromptContractTest {

    /**
     * 正例：开启 DeepSeek 严格 JSON Mode 校验（缺字面量 {@code json} 即回 HTTP 400）后，
     * 经正式 {@code receive} 触发 {@code select_topics}、{@code assess_coverage} 与 {@code execute}，
     * 全部请求零 400 拒绝、每条 {@code json_object} 请求的 {@code system}/{@code user} 均含字面量 JSON，
     * 问答顺利完成 {@code DONE} 并正常入队。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void includesLiteralJsonWordForSelectAssessAndExecuteInJsonMode(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            // 按 DeepSeek 规则拒绝任何 response_format=json_object 但 system/user 缺 "json" 的请求。
            cloud.setRequireJsonWordInJsonMode(true);
            cloud.setClassification("直连测试口令为 BLUE-7", "FACT", List.of());
            cloud.setClassification("直连测试口令是什么？", "QUESTION", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a7-fact",
                                "2026-12-07T12:00:00Z", "2026-12-07T12:00:01Z", "直连测试口令为 BLUE-7", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, fEv, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a7-q",
                                "2026-12-07T12:01:00Z", "2026-12-07T12:01:01Z", "直连测试口令是什么？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText(), "所有 JSON Mode 请求包含字面量 JSON 时问答应顺利完成");
                assertEquals(0, cloud.jsonMode400Count(), "无代理直连不得触发 DeepSeek JSON Mode 400 拒绝");

                // 逐一核验 select_topics、assess_coverage、execute 的实际 HTTP 请求。
                for (String op : List.of("select_topics", "assess_coverage", "execute")) {
                    List<Stage3AMockCloudServer.RecordedModelCall> opCalls = cloud.callsFor(op);
                    assertFalse(opCalls.isEmpty(), "应观测到操作调用: " + op);
                    for (Stage3AMockCloudServer.RecordedModelCall call : opCalls) {
                        if ("json_object".equals(call.body().path("response_format").path("type").asText(""))) {
                            assertTrue(Stage3AMockCloudServer.containsJsonWordInSystemOrUser(call.body().path("messages")),
                                    "操作 " + op + " 使用 json_object 模式时，system 或 user 消息必须包含字面量 JSON");
                        }
                    }
                }

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", send.path("type").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：当上游按 DeepSeek JSON Mode 规则返回 HTTP 400（缺少字面量 {@code json}）时，
     * Alpha 绝不得静默伪造 {@code KNOWN} 结论或向渠道发送答复。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void refusesFabricatedAnswerWhenUpstreamRejectsJsonModeWith400(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("仓库钥匙在 B 柜", "FACT", List.of());
            cloud.setClassification("仓库钥匙在哪个柜？", "QUESTION", List.of());
            cloud.setForceDeepSeekJson400(true);

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a7-neg-f",
                                "2026-12-07T12:10:00Z", "2026-12-07T12:10:01Z", "仓库钥匙在 B 柜", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, fEv, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a7-neg-q",
                                "2026-12-07T12:11:00Z", "2026-12-07T12:11:01Z", "仓库钥匙在哪个柜？", null)),
                        TIMEOUT).path("event_id").asText();

                Thread.sleep(2_000);
                assertTrue(cloud.jsonMode400Count() >= 1, "应已触发上游 DeepSeek JSON Mode 400 拒绝");
                JsonNode prog = harness.sendAndReadJson(progressJson(qEv), TIMEOUT);
                assertNotEquals("KNOWN", prog.path("memory_route").path("answer_status").asText(),
                        "模型端点返回 400 时绝不得伪造 KNOWN 结论");
                assertEquals("empty", harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText(), "模型端点返回 400 时不得向渠道发送答复");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
