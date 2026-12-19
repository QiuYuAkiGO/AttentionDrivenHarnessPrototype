package dev.attention.alpha;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static dev.attention.alpha.AlphaMcpMockCloudServer.*;
import static org.junit.jupiter.api.Assertions.*;

class AlphaStage3A7JsonModePromptContractTest {

    /** 工具协议已取代 JSON Mode，检查首轮、读后答复和异步归纳每一轮的真实 HTTP 请求。 */
    @Test void usesNativeToolsInsteadOfJsonModeForEveryBranch(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            s.fact("直连测试口令 BLUE-7");
            s.read("直连口令是什么？");
            s.reply("BLUE-7");
            var id = s.receive("直连口令是什么？");
            s.outcome(id, "QUEUED");
            s.recorded(id);
            assertEquals(3, s.foreground().size());
            assertEquals(2, s.cloud.requestsForBranch("background_analysis").size());
            for (var request : s.cloud.requests()) {
                var body = request.body();
                assertFalse(body.has("response_format"));
                assertEquals("required", body.path("tool_choice").asText());
                assertFalse(body.path("parallel_tool_calls").asBoolean(true));
                assertFalse(body.path("stream").asBoolean(true));
                assertFalse(request.systemPrompt().isBlank());
                if ("foreground".equals(request.branch())) {
                    assertTrue(request.toolNames().containsAll(List.of("reply_current", "read_topics")));
                    assertFalse(request.toolNames().contains("submit_analysis"));
                } else {
                    assertEquals(List.of("submit_analysis"), request.toolNames());
                }
            }
            assertEquals("BLUE-7", s.next().path("content").asText());
            s.stop();
        }
    }

    @Test void upstreamBadRequestNeverFabricatesAnswerOrRetries(@TempDir Path dir) throws Exception {
        try (var s = new ToolScenario(dir)) {
            s.start();
            s.fact("仓库钥匙在 B 柜");
            s.read("仓库钥匙在哪？");
            s.cloud.enqueueForeground(httpErrorResponse(400, "unsupported response format"));
            var p = s.outcome(s.receive("仓库钥匙在哪？"), "FAILED");
            assertEquals("MODEL_UNAVAILABLE", p.path("interaction").path("error_code").asText());
            assertTrue(p.get("actions").isEmpty());
            assertEquals(3, s.foreground().size());
            assertEquals("empty", s.next().path("type").asText());
            s.stop();
        }
    }
}
