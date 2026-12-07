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
 * 阶段二契约功能 4：目标受众 CITE 证据过滤、模型输入隔离与返回 source_refs 子集核验。
 */
class AlphaStage2EvidenceCitationFilterTest {

    /**
     * 正例：仅通过目标群 CITE 授权的私聊原文能进入模型证据并在出站 source_refs 中返回，纯 READ 原文不得进入模型。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void passesOnlyCiteAuthorizedEvidenceToModelAndReturnsSubsetSourceRefs(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String citeRec = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-cite-src",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "可引用机密ALPHA", null)),
                        TIMEOUT).path("record_id").asText();
                String readRec = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-read-src",
                                "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "仅可读机密BETA", null)),
                        TIMEOUT).path("record_id").asText();

                String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
                assertEquals("DURABLE", harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("cmd-ev-1", citeRec, 1L, targetGroup, "CITE", "允许引用", "2026-12-07T04:00:10Z")),
                        TIMEOUT).path("state").asText());
                assertEquals("DURABLE", harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("cmd-ev-2", readRec, 1L, targetGroup, "READ", "仅允许只读", "2026-12-07T04:00:11Z")),
                        TIMEOUT).path("state").asText());

                ObjectNode ask = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-ask-1",
                        "2026-12-07T04:01:00Z", "2026-12-07T04:01:01Z", "请按授权回答", null);
                putSourceRefs(ask, List.of(Map.entry(citeRec, 1L), Map.entry(readRec, 1L)));
                String askEventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(ask), TIMEOUT)
                        .path("event_id").asText();

                JsonNode done = pollProgress(harness, askEventId,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                // 核验发往 Memory 的读请求面向目标群且使用 HISTORY + CITE。
                assertTrue(mem.readRequests().stream().anyMatch(r ->
                        targetGroup.equals(r.body().path("context").path("conversation_id").asText())
                                && "HISTORY".equals(r.body().path("kind").asText())
                                && "CITE".equals(r.body().path("use").asText())));

                // 仅按目标群受众筛选模型请求，避免误把私聊处理自身原文的调用计入跨会话泄露。
                List<Stage2MockCloudServer.RecordedModelCall> groupCalls = cloud.calls().stream()
                        .filter(c -> c.rawBody().contains(targetGroup))
                        .toList();
                assertFalse(groupCalls.isEmpty(), "应观测到面向目标群受众的模型调用");
                assertTrue(groupCalls.stream().anyMatch(c -> c.rawBody().contains("可引用机密ALPHA")));
                assertTrue(groupCalls.stream().noneMatch(c -> c.rawBody().contains("仅可读机密BETA")));

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", send.path("type").asText());
                assertTrue(send.path("source_refs").toString().contains(citeRec));
                assertFalse(send.path("source_refs").toString().contains(readRec));

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：未获跨会话授权的私聊原文绝不得进入任何模型请求或出站引文集合。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void excludesUnauthorizedCrossConversationEvidenceFromModelRequests(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage2MockCloudServer cloud = new Stage2MockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String secretRec = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-unauth-src",
                                "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "未授权绝密GAMMA", null)),
                        TIMEOUT).path("record_id").asText();

                ObjectNode ask = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-ask-unauth",
                        "2026-12-07T04:01:00Z", "2026-12-07T04:01:01Z", "尝试引用未授权内容", null);
                putSourceRefs(ask, List.of(Map.entry(secretRec, 1L)));
                String askEventId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(ask), TIMEOUT)
                        .path("event_id").asText();

                JsonNode done = pollProgress(harness, askEventId,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
                // 仅检查面向目标群受众的评分与执行请求，确保未授权私聊正文绝不跨会话泄露。
                List<Stage2MockCloudServer.RecordedModelCall> groupCalls = cloud.calls().stream()
                        .filter(c -> c.rawBody().contains(targetGroup))
                        .toList();
                assertFalse(groupCalls.isEmpty(), "应观测到面向目标群受众的模型调用");
                assertTrue(groupCalls.stream().noneMatch(c -> c.rawBody().contains("未授权绝密GAMMA")));

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                if ("send".equals(send.path("type").asText())) {
                    assertFalse(send.path("source_refs").toString().contains(secretRec));
                    assertFalse(send.path("content").asText().contains("未授权绝密GAMMA"));
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
