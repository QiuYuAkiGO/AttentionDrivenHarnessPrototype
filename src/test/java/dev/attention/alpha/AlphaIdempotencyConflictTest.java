package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 6 节：同键同内容幂等重投与同键异内容冲突保留原回执。
 */
class AlphaIdempotencyConflictTest {

    @Test
    void deduplicatesRedeliveryWithEquivalentInstantAndDifferentReceivedAt(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode first = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-idem-1",
                        "2026-12-06T20:00:00+08:00", "2026-12-06T20:00:01+08:00", "幂等原文", null);
                JsonNode r1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(first), TIMEOUT);
                assertEquals("DURABLE", r1.path("state").asText());

                ObjectNode redelivery = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-idem-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:05:00Z", "幂等原文", null);
                JsonNode r2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(redelivery), TIMEOUT);
                assertEquals("DURABLE", r2.path("state").asText());
                assertEquals(r1.path("event_id").asText(), r2.path("event_id").asText());
                assertEquals(r1.path("record_id").asText(), r2.path("record_id").asText());
                assertEquals(r1.path("revision").asLong(), r2.path("revision").asLong());
                assertEquals(r1.path("seq").asLong(), r2.path("seq").asLong());
                assertTrue(r2.path("conflict_seen").isMissingNode());

                String eventId = MockMemoryV2Server.computeEventId(groupConversationId(ALLOWED_GROUP_ID), "m-idem-1");
                assertEquals(1, server.ingestRequestsFor(eventId).size(), "已有 DURABLE 的同键重投不得重复写入 Memory");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    @Test
    void returnsConflictOnSameKeyDifferentContentAndPreservesOriginalReceipt(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode original = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-conf-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "原始内容", null);
                JsonNode r1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(original), TIMEOUT);
                assertEquals("DURABLE", r1.path("state").asText());
                String eventId = r1.path("event_id").asText();

                ObjectNode tampered = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-conf-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:05Z", "被修改后的内容", null);
                JsonNode conflict = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(tampered), TIMEOUT);
                assertEquals("result", conflict.path("type").asText());
                assertEquals("receive", conflict.path("op").asText());
                assertEquals(eventId, conflict.path("event_id").asText());
                assertEquals("CONFLICT", conflict.path("state").asText());
                assertEquals("EVENT_ID_CONTENT_CONFLICT", conflict.path("code").asText());

                JsonNode status = harness.sendAndReadJson(statusJson(eventId), TIMEOUT);
                assertEquals("DURABLE", status.path("state").asText());
                assertEquals(r1.path("record_id").asText(), status.path("record_id").asText());
                assertEquals(r1.path("revision").asLong(), status.path("revision").asLong());
                assertEquals(r1.path("seq").asLong(), status.path("seq").asLong());
                assertTrue(status.path("conflict_seen").asBoolean(), "发生碰撞后 status 必须附带 conflict_seen=true");
                assertEquals(1, server.ingestRequestsFor(eventId).size());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
