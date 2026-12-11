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
 * 阶段 3A 契约 A4：仅对核验后仍为 {@code GAP} 的子问题发起 {@code POST /v2/recall}，核验请求契约
 * （{@code HISTORY/CITE}、{@code profile}、{@code limit<=5}、无 {@code as_of_known_seq}、不调 {@code /v2/cards}），
 * 以及丢弃自问句与非一手 {@code summary}/{@code impression}、Memory 不可用或换流时不得误报无事实。
 */
class AlphaStage3A4NativeGapRecallTest {

    /**
     * 正例：存在 {@code GAP} 时发起 {@code POST /v2/recall}，携带配置的 {@code recallProfile=THINKING}、
     * {@code kind=HISTORY}、{@code use=CITE}、{@code limit<=5}、非空 {@code query}（1–256 码点）且不含
     * {@code as_of_known_seq}，召回候选经 {@code /v2/read} 复核后作答并报告 {@code NATIVE_GAP}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void invokesScopedRecallOnlyForGapWithConfiguredProfileAndReverifiesViaRead(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("项目预算上限是五十万", "FACT", List.of());
            cloud.setClassification("项目预算上限是多少？", "QUESTION", List.of());
            // 强制 assess_coverage 报告 GAP，验证仅在 GAP 时发起 /v2/recall。
            cloud.setHandler("assess_coverage", payload ->
                    "{\"parts\":[{\"id\":\"p1\",\"state\":\"GAP\",\"facts\":[],\"delta_refs\":[],\"gap\":\"核实项目预算上限\"}]}");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), "THINKING"));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a4-f",
                                "2026-12-07T09:20:00Z", "2026-12-07T09:20:01Z", "项目预算上限是五十万", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, fEv, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a4-q",
                                "2026-12-07T09:21:00Z", "2026-12-07T09:21:01Z", "项目预算上限是多少？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                assertFalse(mem.recallRequests().isEmpty(), "存在 GAP 时应调用 POST /v2/recall");
                assertTrue(mem.recallRequests().size() <= 5, "单问原生搜索次数不得超过默认上限 5");
                assertEquals(0, mem.cardsRequests().size(), "3A 不得加载原生卡目录 /v2/cards");

                String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
                for (Stage3AMockMemoryV2Server.RecordedHttp r : mem.recallRequests()) {
                    JsonNode b = r.body();
                    assertEquals("MASTER", b.path("context").path("role").asText());
                    assertEquals(targetGroup, b.path("context").path("conversation_id").asText());
                    assertEquals("HISTORY", b.path("kind").asText());
                    assertEquals("CITE", b.path("use").asText());
                    assertEquals("THINKING", b.path("profile").asText(), "应按配置传递 recallProfile=THINKING");
                    assertTrue(b.path("limit").asInt() >= 1 && b.path("limit").asInt() <= 5);
                    assertFalse(b.has("as_of_known_seq"), "A4 契约规定 /v2/recall 不含 as_of_known_seq");
                    String q = b.path("query").asText("");
                    int cp = q.codePointCount(0, q.length());
                    assertTrue(cp >= 1 && cp <= 256, "缺口查询长度须在 1–256 Unicode 码点内");
                }

                JsonNode route = done.path("memory_route");
                assertEquals("NATIVE_GAP", route.path("path").asText());
                assertEquals(mem.recallRequests().size(), route.path("recall_calls").asInt());
                assertEquals(0, route.path("cards_calls").asInt());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：一方面 {@code /v2/recall} 返回的 {@code summary}/{@code impression} 非一手候选及本问自身字句不得作为
     * 引文进入答复；另一方面 Memory 不可达或换流时必须返回 {@code RETRYABLE}，不得宣称“没有事实”或返回旧材料。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void discardsNonDirectRecallHitsAndReportsRetryableOnMemoryFailure(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            String targetGroup = groupConversationId(ALLOWED_GROUP_ID);
            String summaryId = mem.seedNonDirectRecord(targetGroup, "summary", "inferred", "派生摘要：内部秘密口径");
            String impressionId = mem.seedNonDirectRecord(targetGroup, "impression", "inferred", "派生印象：不可引用线索");

            cloud.setClassification("内部秘密口径是什么？", "QUESTION", List.of());
            cloud.setClassification("Memory故障时查什么？", "QUESTION", List.of());
            cloud.setHandler("assess_coverage", payload ->
                    "{\"parts\":[{\"id\":\"p1\",\"state\":\"GAP\",\"facts\":[],\"delta_refs\":[],\"gap\":\"查找一手证据\"}]}");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1. 仅存在 summary / impression 及本问自身文本时，均不得作为最终引文。
                JsonNode q1Ack = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a4-nondirect",
                                "2026-12-07T09:25:00Z", "2026-12-07T09:25:01Z", "内部秘密口径是什么？", null)),
                        TIMEOUT);
                String q1Ev = q1Ack.path("event_id").asText();
                String q1Rec = q1Ack.path("record_id").asText();
                JsonNode q1Done = pollProgress(harness, q1Ev,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", q1Done.path("state").asText());

                JsonNode send1 = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                if ("send".equals(send1.path("type").asText())) {
                    String refsStr = send1.path("source_refs").toString();
                    assertFalse(refsStr.contains(summaryId), "原生回退必须丢弃 summary 候选");
                    assertFalse(refsStr.contains(impressionId), "原生回退必须丢弃 impression 候选");
                    assertFalse(refsStr.contains(q1Rec), "本问自身提问字句不得为自己的答案作证");
                }

                // 2. 注入 Memory 不可用故障（503），新问不得误报 KNOWN 或用旧材料答复，须报告 RETRYABLE。
                mem.setUnavailable(true);
                String q2Ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a4-fail",
                                "2026-12-07T09:26:00Z", "2026-12-07T09:26:01Z", "Memory故障时查什么？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode q2Prog = pollProgress(harness, q2Ev,
                        n -> "RETRYABLE".equals(n.path("memory_route").path("answer_status").asText())
                                || "UNRESOLVED".equals(n.path("memory_route").path("path").asText()),
                        Duration.ofSeconds(10));
                assertEquals("RETRYABLE", q2Prog.path("memory_route").path("answer_status").asText(),
                        "Memory 不可达时应报告 answer_status=RETRYABLE，不能伪装成无事实");

                mem.setUnavailable(false);
                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
