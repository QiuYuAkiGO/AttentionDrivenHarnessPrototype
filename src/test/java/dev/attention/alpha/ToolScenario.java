package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaMcpTestSupport.*;
import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/** 启动真实 Alpha 子进程。模型、Memory 和适配器均使用回环测试数据。 */
final class ToolScenario implements AutoCloseable {
    final Stage3AMockMemoryV2Server memory = new Stage3AMockMemoryV2Server(
            TOKEN_VALUE, Stage2TestSupport.GRANT_TOKEN_VALUE, CHARACTER_ID);
    final AlphaMcpMockCloudServer cloud;
    final Map<String, String> config;
    private final Path dir;
    private AlphaProcessHarness run;
    private int seq;

    ToolScenario(Path dir) throws Exception {
        this.dir = dir;
        try {
            cloud = new AlphaMcpMockCloudServer();
        } catch (Exception failure) {
            memory.close();
            throw failure;
        }
        try {
            var model = writeMcpModelConfig(dir, cloud.chatUrl());
            config = Stage3ATestSupport.stage3AConfig("state", memory.baseUrl(),
                    "cloud", model.getFileName().toString(), null);
        } catch (Exception failure) {
            close();
            throw failure;
        }
    }

    void start() throws Exception {
        assertNull(run);
        var path = writeConfig(dir.resolve("alpha.properties"), config);
        run = AlphaProcessHarness.start(path, dir, Stage2TestSupport.stage2Env());
        assertEquals("ready", run.readStdoutJson(TIMEOUT).path("type").asText());
    }

    void stop() throws Exception {
        run.closeStdin();
        assertEquals(0, run.waitForExit(TIMEOUT));
        run.close();
        run = null;
    }

    void crash() {
        run.close();
        run = null;
    }

    JsonNode send(String line) throws Exception { return run.sendAndReadJson(line, TIMEOUT); }

    ObjectNode message(String text) {
        String time = java.time.Instant.parse("2026-12-13T09:00:00Z").plusSeconds(++seq).toString();
        return groupReceiveNode("case-" + seq, text, time, time);
    }

    JsonNode receive(ObjectNode frame) throws Exception {
        var result = send(frame.toString());
        assertEquals("DURABLE", result.path("state").asText(), result::toString);
        return result;
    }

    String receive(String text) throws Exception { return receive(message(text)).get("event_id").asText(); }

    JsonNode await(String event, Predicate<JsonNode> condition) throws Exception {
        JsonNode p = Stage2TestSupport.pollProgress(run, event, condition, POLL_TIMEOUT);
        assertTrue(condition.test(p), p::toString);
        return p;
    }

    JsonNode outcome(String event, String expected) throws Exception {
        return await(event, p -> expected.equals(p.path("interaction").path("outcome").asText()));
    }

    void recorded(String event) throws Exception {
        await(event, p -> "RECORDED".equals(p.path("interaction").path("analysis").asText()));
    }

    JsonNode next() throws Exception { return send(AlphaMcpTestSupport.nextSendJson()); }

    JsonNode wiki(Predicate<JsonNode> condition) throws Exception {
        var w = Stage3ATestSupport.pollWikiStatus(run, "group", ALLOWED_GROUP_ID, condition, POLL_TIMEOUT);
        assertTrue(condition.test(w), w::toString);
        return w;
    }

    void tool(String name, Object args) {
        cloud.enqueueForeground(toolCallResponse(cloud.nextCallId(), name, args));
    }

    void analysis(String kind, List<?> spans) {
        cloud.enqueueForBranch("background_analysis", toolCallResponse(cloud.nextCallId(),
                "submit_analysis", Map.of("kind", kind, "fact_spans", spans)));
    }

    JsonNode fact(String text) throws Exception {
        tool("finish_without_reply", Map.of());
        analysis("FACT", List.of());
        var receipt = receive(message(text));
        var event = receipt.get("event_id").asText();
        outcome(event, "NO_REPLY");
        recorded(event);
        return receipt;
    }

    void read(String question, String... pages) {
        tool("read_topics", Map.of("parts", List.of(Map.of(
                "part_id", "p", "question", question, "pages", List.of(pages)))));
    }

    void search(String gap) { tool("search_memory", Map.of("part_id", "p", "gap", gap)); }
    void reply(String text) { tool("reply_current", Map.of("text", text)); }

    List<AlphaMcpMockCloudServer.CapturedRequest> foreground() {
        return cloud.requestsForBranch("foreground");
    }

    JsonNode lastToolResult() throws Exception {
        var message = foreground().getLast().lastMessage();
        assertEquals("tool", message.path("role").asText());
        return AlphaProcessHarness.MAPPER.readTree(message.get("content").asText());
    }

    @Override public void close() {
        if (run != null) run.close();
        try { cloud.close(); }
        finally { memory.close(); }
    }
}
