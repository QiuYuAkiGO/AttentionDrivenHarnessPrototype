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
 * 阶段 3A 契约 A2：先选专题（{@code select_topics}）、再逐子问题判断覆盖（{@code assess_coverage}），
 * 已发布专题纯文档命中零原生搜索，以及拒绝模型非法输出（未知页、越界事实、夹带搜索指令）并纠错不触发 recall。
 */
class AlphaStage3A2TopicSelectAndCoverageTest {

    /**
     * 正例：通过正式 {@code receive} 积累 32 条事实触发发布后，提问先经 {@code select_topics} 与
     * {@code assess_coverage} 核验专题页和原文出处，纯文档命中时 {@code path=DOC_ONLY} 且
     * {@code /v2/recall}、{@code /v2/cards} 真实调用次数均为 0。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void answersFromPublishedTopicsWithZeroRecallAndZeroCards(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 投递 32 条 FACT（满足 B2 立即整理门槛），经正式链路发布第一代专题。
                for (int i = 1; i <= 32; i++) {
                    String content = "日程事实条目#" + i + "：周四评审在三楼会议室";
                    cloud.setClassification(content, "FACT", List.of());
                    String ev = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                            receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a2-f-" + i,
                                    String.format("2026-12-07T08:00:%02dZ", i),
                                    String.format("2026-12-07T08:00:%02dZ", i),
                                    content, null)),
                            TIMEOUT).path("event_id").asText();
                    pollProgress(harness, ev, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                }

                JsonNode pub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("PUBLISHED", pub.path("state").asText(), "32 条事实后应发布首个专题代");

                // 发起纯 QUESTION，验证 DOC_ONLY 零原生搜索路径。
                cloud.setClassification("周四评审在哪个会议室？", "QUESTION", List.of());
                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a2-q",
                                "2026-12-07T08:05:00Z", "2026-12-07T08:05:01Z", "周四评审在哪个会议室？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                JsonNode route = done.path("memory_route");
                assertEquals("DOC_ONLY", route.path("path").asText(), "纯文档命中须报告 DOC_ONLY");
                assertEquals("KNOWN", route.path("answer_status").asText());
                assertEquals(0, route.path("recall_calls").asInt());
                assertEquals(0, route.path("cards_calls").asInt());
                assertEquals(0, mem.recallRequests().size(), "DOC_ONLY 路径真实 /v2/recall 调用必须为 0");
                assertEquals(0, mem.cardsRequests().size(), "3A 路径真实 /v2/cards 调用必须为 0");
                assertFalse(cloud.callsFor("select_topics").isEmpty(), "应先执行 select_topics 选页");
                assertFalse(cloud.callsFor("assess_coverage").isEmpty(), "应执行 assess_coverage 核验覆盖");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：模型在 {@code select_topics} 输出未知页名或夹带搜索指令，或在 {@code assess_coverage} 输出越界
     * {@code fact_index} 与未读引用时，Harness 必须拒绝该输出并走同协议纠错，绝不得借非法输出直接发起
     * {@code /v2/recall}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsUnknownPagesOutOfBoundsFactsAndSmuggledSearchInSelectAndAssess(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("会议室在三楼东侧", "FACT", List.of());
            cloud.setClassification("会议室在几楼？", "QUESTION", List.of());

            // 第一次 select_topics 故意返回不存在的页名并夹带非法 recall 指令；第二次返回合法空页集。
            cloud.enqueueRawResponse("select_topics",
                    "{\"parts\":[{\"id\":\"p1\",\"text\":\"会议室在几楼？\",\"pages\":[\"nonexistent-page\"]}],"
                            + "\"recall\":{\"query\":\"偷渡搜索\"}}");
            // 第一次 assess_coverage 故意返回越界 fact_index 与未读伪造 delta_refs；第二次回落默认合法评估（基于已读增量 SUPPORTED）。
            cloud.enqueueRawResponse("assess_coverage",
                    "{\"parts\":[{\"id\":\"p1\",\"state\":\"SUPPORTED\","
                            + "\"facts\":[{\"name\":\"ghost\",\"fact_index\":99}],"
                            + "\"delta_refs\":[{\"record_id\":\"" + "f".repeat(64) + "\",\"revision\":1}],\"gap\":null}]}");

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String fEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a2-neg-f",
                                "2026-12-07T08:10:00Z", "2026-12-07T08:10:01Z", "会议室在三楼东侧", null)),
                        TIMEOUT).path("event_id").asText();
                pollProgress(harness, fEv, n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a2-neg-q",
                                "2026-12-07T08:11:00Z", "2026-12-07T08:11:01Z", "会议室在几楼？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                // 两次非法输出都应被纠错重试，且不得因偷渡指令发起 /v2/recall。
                assertTrue(cloud.callsFor("select_topics").size() >= 2, "非法选页输出须触发同协议纠错");
                assertTrue(cloud.callsFor("assess_coverage").size() >= 2, "非法覆盖评估输出须触发同协议纠错");
                assertEquals(0, mem.recallRequests().size(), "非法选页/评估输出绝不得借机触发 /v2/recall");
                assertEquals(0, mem.cardsRequests().size(), "3A 绝不得调用 /v2/cards");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
