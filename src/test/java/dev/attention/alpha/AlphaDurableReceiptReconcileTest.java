package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 5 节：持久回执对账、PENDING/DURABLE 状态迁移与非法/404 边界。
 */
class AlphaDurableReceiptReconcileTest {

    @Test
    void reconcilesPendingAfterConnectionDropViaReceiptLookupWithoutRePosting(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            String eventId = MockMemoryV2Server.computeEventId(groupConversationId(ALLOWED_GROUP_ID), "m-drop-1");
            server.enqueueIngestAction(eventId, new MockMemoryV2Server.IngestAction.PersistThenDrop());

            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode msg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-drop-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "断连后补回执", null);
                JsonNode initial = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(msg), TIMEOUT);
                assertEquals("result", initial.path("type").asText());
                assertEquals("receive", initial.path("op").asText());
                assertEquals(eventId, initial.path("event_id").asText());
                assertEquals("PENDING", initial.path("state").asText());
                assertTrue(initial.path("record_id").isMissingNode());
                assertTrue(initial.path("revision").isMissingNode());
                assertTrue(initial.path("seq").isMissingNode());

                JsonNode reconciled = pollStatus(harness, eventId,
                        n -> "DURABLE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                assertNotNull(reconciled);
                assertEquals("status", reconciled.path("op").asText());
                assertEquals("DURABLE", reconciled.path("state").asText());
                assertEquals(MockMemoryV2Server.computeRecordId(SOURCE_INSTANCE, eventId),
                        reconciled.path("record_id").asText());
                assertTrue(reconciled.path("revision").asLong() >= 1);
                assertTrue(reconciled.path("seq").asLong() >= 1);
                assertFalse(server.receiptRequestsFor(eventId).isEmpty(), "对账必须先查询 /v2/receipts");
                assertEquals(1, server.ingestRequestsFor(eventId).size(), "查到 DURABLE 回执后不得重复 POST");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    @Test
    void doesNotRePostOnReceiptHttp404AndRejectsInvalidStatusEventId(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            String eventId = MockMemoryV2Server.computeEventId(groupConversationId(ALLOWED_GROUP_ID), "m-404-1");
            server.enqueueIngestAction(eventId,
                    new MockMemoryV2Server.IngestAction.HttpError(503, "{\"code\":\"STORAGE_UNAVAILABLE\"}"));
            server.setReceiptAction(eventId,
                    new MockMemoryV2Server.ReceiptAction.HttpError(404, "{\"code\":\"NOT_FOUND\"}"));

            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode msg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-404-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "查回执404不得重投", null);
                JsonNode initial = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(msg), TIMEOUT);
                assertEquals("PENDING", initial.path("state").asText());

                Thread.sleep(1500);
                JsonNode status = harness.sendAndReadJson(statusJson(eventId), TIMEOUT);
                assertEquals("PENDING", status.path("state").asText());
                assertEquals(1, server.ingestRequestsFor(eventId).size(), "receipts 返回 HTTP 404 不得触发重投");

                JsonNode badId = harness.sendAndReadJson(statusJson("bad-event-id"), TIMEOUT);
                assertEquals("error", badId.path("type").asText());
                assertEquals("INVALID_INPUT", badId.path("code").asText());
                assertFalse(badId.path("field").asText().isBlank());

                JsonNode missing = harness.sendAndReadJson(statusJson("msg:" + "0".repeat(64)), TIMEOUT);
                assertEquals("result", missing.path("type").asText());
                assertEquals("status", missing.path("op").asText());
                assertEquals("NOT_FOUND", missing.path("state").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
