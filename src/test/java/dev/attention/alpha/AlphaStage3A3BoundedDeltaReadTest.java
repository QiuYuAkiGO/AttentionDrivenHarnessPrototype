package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3ATestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3A 契约 A3：已登记增量按受众序号升序读取、每问严格限额（最多 8 条且 2,048 个 Unicode 码点）、
 * 增量覆盖全部问题时零原生搜索，以及超限时停止并绝不把截断原文当作完整证据。
 */
class AlphaStage3A3BoundedDeltaReadTest {

    /**
     * 正例：少量已登记增量（≤8 条、≤2,048 码点）经 {@code POST /v2/read}（省略 revision、{@code HISTORY/CITE}）
     * 读取并覆盖问题后，直接以 {@code path=USED_DELTA} 作答，零原生搜索且增量计量准确。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void answersFromBoundedDeltasWithZeroRecallAndAccurateCounts(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            String f1 = "门禁密码已更换为 8421";
            String f2 = "新密码即日起生效";
            cloud.setClassification(f1, "FACT", List.of());
            cloud.setClassification(f2, "FACT", List.of());
            cloud.setClassification("现在的门禁密码是多少？", "QUESTION", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String ev1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a3-f1",
                                "2026-12-07T09:00:00Z", "2026-12-07T09:00:01Z", f1, null)),
                        TIMEOUT).path("event_id").asText();
                String ev2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a3-f2",
                                "2026-12-07T09:00:02Z", "2026-12-07T09:00:03Z", f2, null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, ev1, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                pollProgress(harness, ev2, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a3-q",
                                "2026-12-07T09:01:00Z", "2026-12-07T09:01:01Z", "现在的门禁密码是多少？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                JsonNode route = done.path("memory_route");
                assertEquals("USED_DELTA", route.path("path").asText(), "增量支撑答案且未搜库应报告 USED_DELTA");
                assertEquals("KNOWN", route.path("answer_status").asText());
                assertEquals(0, route.path("recall_calls").asInt());
                assertEquals(0, mem.recallRequests().size(), "增量足以覆盖时不得调用 /v2/recall");
                assertTrue(route.path("delta_read_calls").asInt() >= 1);
                assertTrue(route.path("delta_records").asInt() >= 1 && route.path("delta_records").asInt() <= 8);
                assertTrue(route.path("delta_codepoints").asInt() > 0 && route.path("delta_codepoints").asInt() <= 2_048);

                // 核验发往 Memory 的增量读取请求省略 revision 并携带 HISTORY + CITE + context.role=MASTER。
                assertTrue(mem.readRequests().stream().anyMatch(r -> {
                    JsonNode b = r.body();
                    boolean roleOk = "MASTER".equals(b.path("context").path("role").asText())
                            && "HISTORY".equals(b.path("kind").asText())
                            && "CITE".equals(b.path("use").asText());
                    boolean omitRev = b.path("targets").isArray() && !b.path("targets").isEmpty()
                            && !b.path("targets").get(0).hasNonNull("revision");
                    return roleOk && omitRev;
                }), "增量回读须按已知 ID 省略 revision 并使用 HISTORY + CITE + MASTER");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：已登记增量超过 8 条或单条/累计超过 2,048 个 Unicode 码点时，必须在上限处停止、绝不把截断后的
     * 原文当作完整证据送入模型，并对受影响子问题记 {@code GAP}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void stopsAtDeltaBudgetCapWithoutTruncatingAndMarksGap(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            // 构造 10 条长事实（每条 300 码点，共 3,000 码点 > 2,048 码点且 10 条 > 8 条）。
            String pad = "备忘录明细数据".repeat(42);
            for (int i = 1; i <= 10; i++) {
                String text = "第" + i + "条记录：" + pad + "尾部标记#" + i;
                cloud.setClassification(text, "FACT", List.of());
            }
            cloud.setClassification("第10条记录的尾部标记是什么？", "QUESTION", List.of());
            // 当第 10 条未进入已读增量时，assess_coverage 诚实报告 GAP。
            cloud.setHandler("assess_coverage", payload -> {
                String raw = payload.toString();
                if (raw.contains("尾部标记#10")) {
                    return "{\"parts\":[{\"id\":\"p1\",\"state\":\"SUPPORTED\",\"facts\":[],\"delta_refs\":[],\"gap\":null}]}";
                }
                return "{\"parts\":[{\"id\":\"p1\",\"state\":\"GAP\",\"facts\":[],\"delta_refs\":[],\"gap\":\"缺少第10条记录原文\"}]}";
            });

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                for (int i = 1; i <= 10; i++) {
                    String text = "第" + i + "条记录：" + pad + "尾部标记#" + i;
                    String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a3-big-" + i,
                                    String.format("2026-12-07T09:10:%02dZ", i),
                                    String.format("2026-12-07T09:10:%02dZ", i),
                                    text, null)),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(harness, ev, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                }

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a3-big-q",
                                "2026-12-07T09:11:00Z", "2026-12-07T09:11:01Z", "第10条记录的尾部标记是什么？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                JsonNode route = done.path("memory_route");
                assertTrue(route.path("delta_records").asInt() <= 8,
                        "单问增量条数不得超过 8 条，实际=" + route.path("delta_records").asInt());
                assertTrue(route.path("delta_codepoints").asInt() <= 2_048,
                        "单问增量码点数不得超过 2,048，实际=" + route.path("delta_codepoints").asInt());
                // 超限未读部分须记 GAP 并转入原生搜索，而非截断原文伪装命中。
                assertEquals("NATIVE_GAP", route.path("path").asText(),
                        "超出增量上限且存在未读相关事实时应记 GAP 并进入原生缺口搜索");
                assertTrue(mem.recallRequests().size() >= 1);

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
