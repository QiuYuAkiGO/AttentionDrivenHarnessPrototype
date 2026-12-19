package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import dev.attention.alpha.AlphaMcpMockCloudServer.CapturedRequest;
import dev.attention.alpha.AlphaMcpMockCloudServer.ScriptedResponse;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static dev.attention.alpha.AlphaMcpMockCloudServer.toolCallResponse;
import static dev.attention.alpha.AlphaProcessHarness.MAPPER;

/** 通过真实工具调用驱动专题测试，用同一个模型桩记录前台、归纳和整理请求。 */
final class Stage3BMockCloudServer implements AutoCloseable {
    private final AlphaMcpMockCloudServer cloud = new AlphaMcpMockCloudServer();
    private final Map<String, Object> classifications = new ConcurrentHashMap<>();
    private final Map<String, Function<JsonNode, String>> handlers = new ConcurrentHashMap<>();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger maxConcurrent = new AtomicInteger();
    private record Hold(String branch, CountDownLatch entered, CountDownLatch release, long seconds) {}
    private volatile Hold hold;

    Stage3BMockCloudServer() throws IOException {
        for (String branch : List.of("foreground", "background_analysis",
                "background_dream_analyze", "background_dream_organize")) {
            cloud.setBranchFallback(branch, this::reply);
        }
    }

    String url() { return cloud.chatUrl(); }

    void setClassification(String needle, String kind, List<int[]> spans) {
        classifications.put(needle, Map.of("kind", kind, "fact_spans",
                spans.stream().map(span -> Map.of("start", span[0], "end", span[1])).toList()));
    }

    void setHandler(String operation, Function<JsonNode, String> handler) {
        handlers.put("background_" + operation, handler);
    }

    void holdFirstOperation(String operation, CountDownLatch entered, CountDownLatch release) {
        holdFirstOperation(operation, entered, release, 60);
    }

    void holdFirstOperation(String operation, CountDownLatch entered, CountDownLatch release, long seconds) {
        hold = new Hold(operation.equals("execute") ? "foreground" : "background_" + operation,
                entered, release, seconds);
    }

    List<CapturedRequest> callsFor(String operation) {
        return cloud.requestsForBranch("background_" + operation);
    }

    int maxConcurrentCalls() { return maxConcurrent.get(); }

    private ScriptedResponse reply(CapturedRequest req) {
        maxConcurrent.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
        try {
            Hold pending = hold;
            if (pending != null && pending.branch().equals(req.branch())) {
                hold = null;
                pending.entered().countDown();
                pending.release().await(pending.seconds(), TimeUnit.SECONDS);
            }
            JsonNode input = MAPPER.readTree(req.firstUserContent());
            String id = cloud.nextCallId();
            if ("foreground".equals(req.branch()))
                return toolCallResponse(id, "finish_without_reply", Map.of());
            if ("background_analysis".equals(req.branch())) {
                String text = input.path("target").path("text").asText();
                Object args = classifications.entrySet().stream().filter(e -> text.contains(e.getKey()))
                        .map(Map.Entry::getValue).findFirst().orElse(Map.of("kind", "FACT", "fact_spans", List.of()));
                return toolCallResponse(id, "submit_analysis", args);
            }
            boolean analyze = "background_dream_analyze".equals(req.branch());
            String name = analyze ? "submit_notes" : "submit_pages";
            var handler = handlers.get(req.branch());
            if (handler != null) return toolCallResponse(id, name, MAPPER.readTree(handler.apply(input)));

            var refs = MAPPER.createArrayNode();
            for (var source : input.path("batch_sources")) refs.add(source.path("ref"));
            var facts = List.of(Map.of("text", "本批已核验事实汇总", "refs", refs));
            if (analyze) return toolCallResponse(id, name, Map.of("notes", facts));
            return toolCallResponse(id, name, Map.of("pages", List.of(Map.of(
                    "name", "ops-notes", "title", "运维记录", "description", "本受众已确认的运维与日程事实",
                    "facts", facts, "links", List.of()))));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return AlphaMcpMockCloudServer.httpErrorResponse(503, "Interrupted");
        } finally {
            inFlight.decrementAndGet();
        }
    }

    @Override public void close() { cloud.close(); }
}
