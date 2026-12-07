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
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 7 节：有状态重启恢复（先查回执后按 200 NOT_FOUND 重投、白名单缩小停止派发）。
 */
class AlphaStatefulRestartTest {

    @Test
    void recoversPendingViaReceiptThenRePostsAfter200NotFoundAndKeepsDurableOnRestart(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            String grpConv = groupConversationId(ALLOWED_GROUP_ID);
            String eventA = MockMemoryV2Server.computeEventId(grpConv, "m-rst-a");
            String eventB = MockMemoryV2Server.computeEventId(grpConv, "m-rst-b");
            server.enqueueIngestAction(eventA,
                    new MockMemoryV2Server.IngestAction.HttpError(503, "{\"code\":\"STORAGE_UNAVAILABLE\"}"));
            server.setReceiptAction(eventA,
                    new MockMemoryV2Server.ReceiptAction.HttpError(503, "{\"code\":\"STORAGE_UNAVAILABLE\"}"));

            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            JsonNode durableB;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                ObjectNode msgA = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-rst-a",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "重启后恢复待写", null);
                assertEquals("PENDING", run1.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(msgA), TIMEOUT).path("state").asText());

                ObjectNode msgB = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-rst-b",
                        "2026-12-06T12:00:02Z", "2026-12-06T12:00:03Z", "重启前已完成", null);
                durableB = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(msgB), TIMEOUT);
                assertEquals("DURABLE", durableB.path("state").asText());

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            server.setReceiptAction(eventA, null);
            server.clearRequestLogs();

            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode recoveredA = pollStatus(run2, eventA,
                        n -> "DURABLE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                assertNotNull(recoveredA);
                assertEquals("DURABLE", recoveredA.path("state").asText());
                assertEquals(MockMemoryV2Server.computeRecordId(SOURCE_INSTANCE, eventA),
                        recoveredA.path("record_id").asText());

                List<String> timeline = server.httpTimeline();
                int receiptIdx = timeline.indexOf("GET /v2/receipts " + eventA + " -> 200 NOT_FOUND");
                int ingestIdx = timeline.indexOf("POST /v2/ingest " + eventA);
                assertTrue(receiptIdx >= 0 && ingestIdx > receiptIdx,
                        "重启恢复必须先 GET /v2/receipts 返回 200 NOT_FOUND 后才重投 POST: " + timeline);

                JsonNode statusB = run2.sendAndReadJson(statusJson(eventB), TIMEOUT);
                assertEquals("DURABLE", statusB.path("state").asText());
                assertEquals(durableB.path("record_id").asText(), statusB.path("record_id").asText());
                assertEquals(durableB.path("seq").asLong(), statusB.path("seq").asLong());
                assertTrue(server.ingestRequestsFor(eventB).isEmpty(), "已完成事件重启后不得重复写入");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }

    @Test
    void doesNotDispatchExcludedPendingWhenWhitelistShrinksOnRestart(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            String eventId = MockMemoryV2Server.computeEventId(groupConversationId(ALLOWED_GROUP_ID), "m-shrink-1");
            server.enqueueIngestAction(eventId,
                    new MockMemoryV2Server.IngestAction.HttpError(503, "{\"code\":\"STORAGE_UNAVAILABLE\"}"));
            server.setReceiptAction(eventId,
                    new MockMemoryV2Server.ReceiptAction.HttpError(503, "{\"code\":\"STORAGE_UNAVAILABLE\"}"));

            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());
                ObjectNode msg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-shrink-1",
                        "2026-12-06T12:00:00Z", "2026-12-06T12:00:01Z", "白名单缩小前待写", null);
                assertEquals("PENDING", run1.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(msg), TIMEOUT).path("state").asText());
                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            server.setReceiptAction(eventId, null);
            server.clearRequestLogs();
            Map<String, String> shrunk = defaultConfig("state", server.baseUrl());
            shrunk.put("allowedGroupIds", "");
            writeConfig(config, shrunk);

            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                Thread.sleep(1000);

                JsonNode status = run2.sendAndReadJson(statusJson(eventId), TIMEOUT);
                assertEquals("NOT_FOUND", status.path("state").asText(), "会话已不在当前白名单时 status 应返回 NOT_FOUND");
                assertTrue(server.ingestRequestsFor(eventId).isEmpty(), "白名单缩小后不得继续向 Memory 派发");
                assertTrue(server.receiptRequestsFor(eventId).isEmpty(), "白名单缩小后不得继续向 Memory 对账");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }
}
