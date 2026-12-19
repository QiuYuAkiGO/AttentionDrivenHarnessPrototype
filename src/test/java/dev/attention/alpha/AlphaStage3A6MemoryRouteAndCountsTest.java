package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A6MemoryRouteAndCountsTest {

    @Test void publicInteractionCountsMatchPhysicalCallsAndHideEvidence(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            s.fact("物资编号 Z99");
            s.read("物资编号？");
            s.search("物资编号");
            s.search("物资编号");
            s.search("库存地点");
            s.reply("已查询");
            var p = s.outcome(s.receive("物资编号？"), "QUEUED");
            var route = p.get("interaction");
            assertEquals("alpha-tools/1", route.get("protocol").asText());
            assertEquals(1, route.get("read_topics_calls").intValue());
            assertEquals(2, s.memory.recallRequests().size(), "相同缺口必须复用查询结果");
            assertEquals(s.memory.recallRequests().size(), route.get("recall_calls").intValue());
            assertTrue(s.memory.cardsRequests().isEmpty());
            assertEquals(0, route.get("cards_calls").intValue());
            assertTrue(route.get("error_code").isNull());
            assertFalse(p.has("memory_route"));
            assertFalse(p.toString().contains("Z99"));
            assertFalse(p.toString().contains("库存地点"));
            s.stop();
        }
    }

    @Test void removalFromWhitelistHidesProgressAndQueuedDeliveryAcrossRestart(@TempDir Path dir)
            throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            s.fact("编号 Z99");
            s.read("物资编号？");
            s.search("物资编号");
            s.reply("物资编号为 Z99");
            String event = s.receive("物资编号？");
            var p = s.outcome(event, "QUEUED");
            assertEquals(1, p.get("interaction").get("recall_calls").intValue());
            assertEquals(1, p.get("actions").size());
            s.stop();
            s.config.put("allowedGroupIds", "");
            s.start();
            var filtered = s.send(Stage2TestSupport.progressJson(event));
            assertEquals("NOT_FOUND", filtered.path("state").asText());
            assertFalse(filtered.has("actions") || filtered.has("interaction"));
            assertFalse(filtered.toString().contains("Z99"));
            var next = s.next();
            assertNotEquals("send", next.path("type").asText());
            assertFalse(next.toString().contains("Z99"));
            s.stop();
        }
    }
}
