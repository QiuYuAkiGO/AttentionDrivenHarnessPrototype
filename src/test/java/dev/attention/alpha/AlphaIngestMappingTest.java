package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 4 节：原文映射（群聊/私聊/reply_to）与本地排他写存储保护。
 */
class AlphaIngestMappingTest {

    @Test
    void mapsGroupReplyToAndPrivatePayloadsPerMemoryV2Contract(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode m1 = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-map-1",
                        "2026-12-06T20:00:00+08:00", "2026-12-06T20:00:01+08:00", "  原文保持原样  ", null);
                JsonNode r1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(m1), TIMEOUT);
                assertEquals("DURABLE", r1.path("state").asText());

                String grpConv = groupConversationId(ALLOWED_GROUP_ID);
                String ev1 = MockMemoryV2Server.computeEventId(grpConv, "m-map-1");
                JsonNode p1 = server.ingestRequestsFor(ev1).getFirst().body();
                assertEquals(SOURCE_INSTANCE, p1.path("source_instance").asText());
                assertEquals("observation", p1.path("kind").asText());
                assertTrue(p1.path("occurred_at").asText().endsWith("Z"));
                assertEquals(Instant.parse("2026-12-06T12:00:00Z"), Instant.parse(p1.path("occurred_at").asText()));
                assertEquals("  原文保持原样  ", p1.path("content").asText());
                assertEquals("100001", p1.path("speaker").asText());
                assertEquals(grpConv, p1.path("source_venue").asText());
                assertEquals("private", p1.path("privacy").asText());
                assertEquals(CHARACTER_ID, p1.path("context").path("character_id").asText());
                assertEquals(grpConv, p1.path("context").path("conversation_id").asText());
                assertEquals(grpConv, p1.path("context").path("session_id").asText());
                assertEquals("100001", p1.path("context").path("actor_id").asText());
                assertEquals("MASTER", p1.path("context").path("role").asText());
                assertTrue(p1.path("context").path("qq").isMissingNode());
                assertEquals("qq", p1.path("channel").path("platform").asText());
                assertEquals("qq_group", p1.path("channel").path("type").asText());
                assertTrue(p1.path("reply_to").isMissingNode());

                ObjectNode m2 = receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-map-2",
                        "2026-12-06T12:01:00Z", "2026-12-06T12:01:01Z", "回复上一条", "m-map-1");
                assertEquals("DURABLE", harness.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(m2), TIMEOUT).path("state").asText());
                JsonNode p2 = server.ingestRequestsFor(MockMemoryV2Server.computeEventId(grpConv, "m-map-2"))
                        .getFirst().body();
                assertEquals(r1.path("record_id").asText(), p2.path("reply_to").path("record_id").asText());
                assertEquals(r1.path("revision").asLong(), p2.path("reply_to").path("revision").asLong());

                ObjectNode prv = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-prv-map",
                        "2026-12-06T12:02:00Z", "2026-12-06T12:02:01Z", "私聊原文", null);
                assertEquals("DURABLE", harness.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(prv), TIMEOUT).path("state").asText());
                String prvConv = privateConversationId(ALLOWED_PRIVATE_PEER_ID);
                JsonNode p3 = server.ingestRequestsFor(MockMemoryV2Server.computeEventId(prvConv, "m-prv-map"))
                        .getFirst().body();
                assertEquals("qq_private", p3.path("channel").path("type").asText());
                assertEquals("MASTER", p3.path("context").path("role").asText());
                assertEquals(ACCOUNT_ID, p3.path("context").path("qq").path("account_id").asText());
                assertEquals(ALLOWED_PRIVATE_PEER_ID, p3.path("context").path("qq").path("peer_id").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    @Test
    void rejectsSecondWriterOnSameDataDirectoryWithLocalStorageUnavailable(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness first = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", first.readStdoutJson(TIMEOUT).path("type").asText());

                try (AlphaProcessHarness second = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                    assertNotEquals(0, second.waitForExit(TIMEOUT));
                    assertTrue(second.stdoutLines().isEmpty(), "排他写目录不可用时不应输出 ready");
                    assertTrue(server.ingestRequests().isEmpty());

                    JsonNode fatal = second.lastStderrFatalJson();
                    assertEquals("fatal", fatal.path("type").asText());
                    assertEquals("LOCAL_STORAGE_UNAVAILABLE", fatal.path("code").asText());
                    assertFalse(fatal.path("field").asText().isBlank());
                }

                first.closeStdin();
                assertEquals(0, first.waitForExit(TIMEOUT));
            }
        }
    }
}
