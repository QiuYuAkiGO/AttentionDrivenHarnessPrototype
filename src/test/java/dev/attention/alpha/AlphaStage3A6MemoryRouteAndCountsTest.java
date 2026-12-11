package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3ATestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3A 契约 A6：{@code progress(event_id)} 附带完整 {@code memory_route} 与分项物理调用计数，
 * 优先按实际搜索归类 {@code NATIVE_GAP}，以及白名单变化后查询重新过滤不回显旧正文。
 */
class AlphaStage3A6MemoryRouteAndCountsTest {

    /**
     * 正例：问答完成后 {@code progress(event_id).memory_route} 完整包含 {@code generation_id}、
     * {@code parts[{id,basis,refs}]}、{@code answer_status}、{@code path} 以及 7 项分列计数
     * （{@code recall_calls,cards_calls,page_read_calls,source_read_calls,delta_read_calls,delta_records,delta_codepoints}）。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void reportsCompleteMemoryRouteAndPhysicalCallCountersInProgress(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("测试服务器端口为 18080", "FACT", List.of());
            cloud.setClassification("测试服务器端口是多少？", "QUESTION", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a6-f",
                                "2026-12-07T11:00:00Z", "2026-12-07T11:00:01Z", "测试服务器端口为 18080", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, fEv, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a6-q",
                                "2026-12-07T11:01:00Z", "2026-12-07T11:01:01Z", "测试服务器端口是多少？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                JsonNode route = done.path("memory_route");
                assertTrue(route.isObject(), "progress 应附带 memory_route 对象");
                assertTrue(route.has("generation_id"), "memory_route 须包含 generation_id（可为 null）");
                assertTrue(route.path("parts").isArray() && !route.path("parts").isEmpty(), "parts 须非空");
                for (JsonNode part : route.path("parts")) {
                    assertFalse(part.path("id").asText("").isBlank());
                    assertTrue(List.of("DOCUMENT", "DELTA", "BOTH", "NATIVE", "UNKNOWN")
                            .contains(part.path("basis").asText()));
                    assertTrue(part.path("refs").isArray());
                }
                assertTrue(List.of("KNOWN", "PARTIAL", "INSUFFICIENT", "RETRYABLE")
                        .contains(route.path("answer_status").asText()));
                assertTrue(List.of("DOC_ONLY", "CHECKED_DELTA", "USED_DELTA", "NATIVE_GAP", "UNRESOLVED")
                        .contains(route.path("path").asText()));

                // 验证 A6 规定的 7 项物理调用与增量计量字段齐备且非负。
                for (String field : List.of("recall_calls", "cards_calls", "page_read_calls",
                        "source_read_calls", "delta_read_calls", "delta_records", "delta_codepoints")) {
                    assertTrue(route.has(field) && route.path(field).isIntegralNumber() && route.path(field).asInt() >= 0,
                            "memory_route 缺少合法整数字段: " + field);
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：一旦发生过 {@code /v2/recall}，即使最终仍选用已有证据作答，{@code path} 也必须记为
     * {@code NATIVE_GAP}（不得伪装成 {@code DOC_ONLY}/{@code USED_DELTA}）；并且将该群移出白名单重启后，
     * 查询旧 {@code progress(event_id)} 不得回显旧正文。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void classifiesAnyRecallAsNativeGapAndHidesOldContentAfterWhitelistRemoval(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("敏感部署密钥后缀为 Z99", "FACT", List.of());
            cloud.setClassification("部署密钥后缀是什么？", "QUESTION", List.of());
            // 强制触发一次原生搜索，再在 execute 中引用一手证据作答。
            cloud.setHandler("assess_coverage", payload ->
                    "{\"parts\":[{\"id\":\"p1\",\"state\":\"GAP\",\"facts\":[],\"delta_refs\":[],\"gap\":\"核对密钥后缀\"}]}");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            String qEv;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a6-neg-f",
                                "2026-12-07T11:10:00Z", "2026-12-07T11:10:01Z", "敏感部署密钥后缀为 Z99", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(run1, fEv, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                qEv = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a6-neg-q",
                                "2026-12-07T11:11:00Z", "2026-12-07T11:11:01Z", "部署密钥后缀是什么？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(run1, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("NATIVE_GAP", done.path("memory_route").path("path").asText(),
                        "只要实际调用过 /v2/recall，path 必须归类为 NATIVE_GAP");
                assertTrue(done.path("memory_route").path("recall_calls").asInt() >= 1);

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            // 将该群移出白名单后重启，核验 progress 查询按阶段二重新过滤且不回显旧正文。
            Map<String, String> narrowed = stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null);
            narrowed.put("allowedGroupIds", "");
            Path cfg2 = writeConfig(tempDir.resolve("alpha-narrow.properties"), narrowed);
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg2, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode filtered = run2.sendAndReadJson(progressJson(qEv), TIMEOUT);
                assertFalse(filtered.toString().contains("Z99"),
                        "移出白名单后查询旧 progress 不得回显旧正文");

                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }
}
