package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 2：撤权命令、独立凭据核验与重复撤权失效边界。
 */
class AlphaStage2RevokePropagationTest {

    /**
     * 正例：原作者在白名单私聊撤销活跃授权，核对回执 grant_id、精简载荷与 cmd: 只读状态查询。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void revokesActiveGrantWithDistinctTokenAndSupportsCmdStatusQuery(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server server = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", server.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode src = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-rsrc-1",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "待撤权原文", null);
                JsonNode ing = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(src), TIMEOUT);
                ObjectNode grant = grantNode("cmd-rg-1", ing.path("record_id").asText(), ing.path("revision").asLong(),
                        groupConversationId(ALLOWED_GROUP_ID), "CITE", "临时授权", "2026-12-07T04:00:10Z");
                JsonNode granted = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(grant), TIMEOUT);
                String grantId = granted.path("grant_id").asText();

                ObjectNode revoke = revokeNode("cmd-rv-1", grantId, "撤回群内引用");
                JsonNode revoked = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(revoke), TIMEOUT);
                assertEquals("result", revoked.path("type").asText());
                assertEquals("revoke", revoked.path("op").asText());
                assertEquals("DURABLE", revoked.path("state").asText());
                assertEquals(grantId, revoked.path("grant_id").asText());
                assertTrue(revoked.path("seq").asLong() >= 1);

                // 核验撤权 HTTP 载荷仅含契约允许字段且携带独立渠道凭据。
                assertEquals(1, server.revokeRequests().size());
                var httpReq = server.revokeRequests().getFirst();
                assertEquals("Bearer " + GRANT_TOKEN_VALUE, httpReq.auth());
                assertEquals("/v2/visibility-grants/" + grantId + "/revoke", httpReq.path());
                assertEquals("撤回群内引用", httpReq.body().path("reason").asText());
                assertTrue(httpReq.body().path("source_ref").isMissingNode());

                // status 应支持查询 cmd: 控制命令状态且返回同一 grant_id。
                JsonNode status = harness.sendAndReadJson(statusJson(revoked.path("event_id").asText()), TIMEOUT);
                assertEquals("DURABLE", status.path("state").asText());
                assertEquals(grantId, status.path("grant_id").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：新命令重复撤销已失效授权保留 GRANT_INACTIVE；非私聊群内发起撤权被拒绝且不调用 Memory。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void refusesSecondRevokeWithGrantInactiveAndRejectsNonPrivateRevoke(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server server = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", server.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode src = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-rsrc-2",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "重复撤权原文", null);
                JsonNode ing = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(src), TIMEOUT);
                ObjectNode grant = grantNode("cmd-rg-2", ing.path("record_id").asText(), ing.path("revision").asLong(),
                        groupConversationId(ALLOWED_GROUP_ID), "CITE", "授权", "2026-12-07T04:00:10Z");
                String grantId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(grant), TIMEOUT)
                        .path("grant_id").asText();

                assertEquals("DURABLE", harness.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(revokeNode("cmd-rv-2", grantId, "首次撤权")),
                        TIMEOUT).path("state").asText());

                // 另一条新命令撤销已失效授权，须返回 REFUSED 并保留远端 GRANT_INACTIVE 与 HTTP 409。
                JsonNode second = harness.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(revokeNode("cmd-rv-3", grantId, "二次撤权")),
                        TIMEOUT);
                assertEquals("REFUSED", second.path("state").asText());
                assertEquals("GRANT_INACTIVE", second.path("code").asText());
                assertEquals(409, second.path("http_status").asInt());

                // 群聊信封不得发起撤权，本地即拒绝且不增加远端撤权调用次数。
                int countBefore = server.revokeRequests().size();
                ObjectNode groupRevoke = revokeNode("cmd-rv-grp", grantId, "群内越权撤权");
                groupRevoke.put("chat_type", "group");
                groupRevoke.put("chat_id", ALLOWED_GROUP_ID);
                JsonNode grpResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(groupRevoke), TIMEOUT);
                assertNotEquals("DURABLE", grpResp.path("state").asText());
                assertEquals(countBefore, server.revokeRequests().size());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
