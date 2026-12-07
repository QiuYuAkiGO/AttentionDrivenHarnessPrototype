package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 1：原作者按修订授权（独立授权凭据、幂等重投与重复授权 GRANT_EXISTS）。
 */
class AlphaStage2AuthorGrantTest {

    /**
     * 正例：原作者在白名单私聊中按精确修订授权目标群 CITE，校验独立凭据、幂等重投与重复新命令冲突。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void authorGrantsCiteViaPrivateDmWithDistinctTokenAndHandlesIdempotency(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server server = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", server.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode src = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-gsrc-1",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "原作者私聊原文", null);
                JsonNode ingested = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(src), TIMEOUT);
                assertEquals("DURABLE", ingested.path("state").asText());
                String recordId = ingested.path("record_id").asText();
                long revision = ingested.path("revision").asLong();

                String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
                ObjectNode grant1 = grantNode("cmd-g-1", recordId, revision, targetGroup, "CITE", "允许群引用",
                        "2026-12-07T04:00:10Z");
                JsonNode r1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(grant1), TIMEOUT);
                assertEquals("result", r1.path("type").asText());
                assertEquals("grant", r1.path("op").asText());
                assertEquals(computeCommandEventId(privateConversationId(ALLOWED_PRIVATE_PEER_ID), "cmd-g-1"),
                        r1.path("event_id").asText());
                assertEquals("DURABLE", r1.path("state").asText());
                assertEquals(recordId, r1.path("record_id").asText());
                assertEquals(revision, r1.path("revision").asLong());
                assertFalse(r1.path("grant_id").asText().isBlank());

                // 核验发往 Memory 的授权请求使用独立渠道凭据与 ORCHESTRATOR 角色。
                assertEquals(1, server.grantRequests().size());
                var httpReq = server.grantRequests().getFirst();
                assertEquals("Bearer " + GRANT_TOKEN_VALUE, httpReq.auth());
                assertEquals("ORCHESTRATOR", httpReq.body().path("context").path("role").asText());
                assertEquals(ALLOWED_PRIVATE_PEER_ID, httpReq.body().path("context").path("qq").path("peer_id").asText());

                // 同键重投（仅变更 received_at）应沿用原回执，不得重复写入 Memory。
                ObjectNode retry = grantNode("cmd-g-1", recordId, revision, targetGroup, "CITE", "允许群引用",
                        "2026-12-07T04:00:20Z");
                JsonNode r2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(retry), TIMEOUT);
                assertEquals("DURABLE", r2.path("state").asText());
                assertEquals(r1.path("grant_id").asText(), r2.path("grant_id").asText());
                assertEquals(1, server.grantRequests().size());

                // 另一条新命令重复授予相同活跃权限应保留 GRANT_EXISTS。
                ObjectNode dup = grantNode("cmd-g-2", recordId, revision, targetGroup, "CITE", "重复授权",
                        "2026-12-07T04:00:30Z");
                JsonNode r3 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(dup), TIMEOUT);
                assertEquals("REFUSED", r3.path("state").asText());
                assertEquals("GRANT_EXISTS", r3.path("code").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：未配置独立授权凭据时授撤权报 AUTHOR_CHANNEL_NOT_CONFIGURED；授权凭据与普通凭据相同时启动报 INVALID_CONFIG。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsGrantWhenAuthorChannelNotConfiguredOrSharesNormalToken(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server server = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path noGrantCfg = writeConfig(tempDir.resolve("no-grant.properties"),
                    defaultConfig("state-no-grant", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(noGrantCfg, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());
                ObjectNode grant = grantNode("cmd-ng-1", "a".repeat(64), 1L,
                        groupConversationId(ALLOWED_GROUP_ID), "CITE", "未配置渠道凭据", "2026-12-07T04:00:10Z");
                JsonNode resp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(grant), TIMEOUT);
                assertEquals("AUTHOR_CHANNEL_NOT_CONFIGURED", resp.path("code").asText());
                assertTrue(server.grantRequests().isEmpty(), "未配置授权渠道凭据时不得调用 Memory 授权路由");
                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }

            // 授权渠道凭据与普通凭据值相同时，启动阶段即应拒绝并输出 INVALID_CONFIG。
            Path sameTokenCfg = writeConfig(tempDir.resolve("same-token.properties"),
                    stage2Config("state-same", server.baseUrl(), "mock", null));
            Map<String, String> sameEnv = Map.of(TOKEN_ENV, TOKEN_VALUE, GRANT_TOKEN_ENV, TOKEN_VALUE);
            try (AlphaProcessHarness bad = AlphaProcessHarness.start(sameTokenCfg, tempDir, sameEnv)) {
                assertNotEquals(0, bad.waitForExit(TIMEOUT));
                assertTrue(bad.stdoutLines().isEmpty());
                JsonNode fatal = bad.lastStderrFatalJson();
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
            }
        }
    }
}
