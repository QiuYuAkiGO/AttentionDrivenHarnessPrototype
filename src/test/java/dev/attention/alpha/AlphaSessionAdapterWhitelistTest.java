package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 3 节：SessionAdapter 入站信封、白名单过滤、自发回显忽略与非法输入拒绝。
 */
class AlphaSessionAdapterWhitelistTest {

    @Test
    void acceptsWhitelistedGroupAndPrivateInboundMessages(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode grp = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-grp-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "群内消息", null);
                JsonNode grpResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(grp), TIMEOUT);
                assertEquals("result", grpResp.path("type").asText());
                assertEquals("receive", grpResp.path("op").asText());
                assertEquals("DURABLE", grpResp.path("state").asText());
                assertEquals(MockMemoryV2Server.computeEventId(groupConversationId(ALLOWED_GROUP_ID), "m-grp-1"),
                        grpResp.path("event_id").asText());

                ObjectNode prv = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-prv-1",
                        "2026-12-06T12:01:00Z", "2026-12-06T12:01:01Z", "私聊消息", null);
                JsonNode prvResp = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(prv), TIMEOUT);
                assertEquals("result", prvResp.path("type").asText());
                assertEquals("DURABLE", prvResp.path("state").asText());
                assertEquals(MockMemoryV2Server.computeEventId(privateConversationId(ALLOWED_PRIVATE_PEER_ID), "m-prv-1"),
                        prvResp.path("event_id").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    @Test
    void ignoresOutOfScopeAndSelfEchoAndRejectsInvalidEnvelopeWithoutCallingMemory(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode nonWhitelist = receiveNode("group", "999999999", "100001", "m-out-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "非白名单群内容", null);
                JsonNode ignored1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(nonWhitelist), TIMEOUT);
                assertEquals("ignored", ignored1.path("type").asText());
                assertEquals("OUT_OF_SCOPE", ignored1.path("code").asText());
                assertFalse(ignored1.toString().contains("999999999"));
                assertFalse(ignored1.toString().contains("m-out-1"));

                ObjectNode selfEcho = receiveNode("group", ALLOWED_GROUP_ID, ACCOUNT_ID, "m-self-1",
                        "2026-12-06T12:00:02Z", "2026-12-06T12:00:03Z", "自发回显", null);
                JsonNode ignored2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(selfEcho), TIMEOUT);
                assertEquals("ignored", ignored2.path("type").asText());
                assertEquals("OUT_OF_SCOPE", ignored2.path("code").asText());

                ObjectNode unknownField = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-bad-1",
                        "2026-12-06T12:00:04Z", "2026-12-06T12:00:05Z", "夹带未知字段", null);
                unknownField.put("role", "ADMIN");
                JsonNode err1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(unknownField), TIMEOUT);
                assertEquals("error", err1.path("type").asText());
                assertEquals("INVALID_INPUT", err1.path("code").asText());
                assertFalse(err1.path("field").asText().isBlank());

                JsonNode err2 = harness.sendAndReadJson("{broken-json", TIMEOUT);
                assertEquals("error", err2.path("type").asText());
                assertEquals("INVALID_INPUT", err2.path("code").asText());
                assertEquals("frame", err2.path("field").asText());

                assertTrue(server.ingestRequests().isEmpty(), "被忽略或拒绝的入站不得请求 Memory");
                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
