package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 契约 B1：确认可触发下一代整理的事实变更登记、同键幂等去重与跨会话授权/修订登记，
 * 以及纯查询、状态查询与白名单外受众不得制造事实或泄露其他受众状态。
 */
class AlphaStage3B1FactRegistrationTest {

    /**
     * 正例：{@code FACT}、{@code MIXED}、来源 {@code REPLACE} 修订及面向目标群的跨会话 {@code CITE} 授权
     * 均向目标受众登记待整理条目并推进 {@code pending_count}；重复投递同一 {@code message_id} 幂等去重不重复计数。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void registersFactsMixedCorrectionsAndGrantsDeduplicatedByEventKey(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            cloud.setClassification("仓库在西区二号门", "FACT", List.of());
            cloud.setClassification("钥匙放在前台，今晚谁值班？", "MIXED", List.of(new int[]{0, 6}));
            cloud.setClassification("私聊备忘：备用发电机满油", "FACT", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 初始状态必须为 ABSENT、generation_id=null、revision=0、fact_watermark=0、oldest_pending_ms=null。
                JsonNode init = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("result", init.path("type").asText());
                assertEquals("wiki_status", init.path("op").asText());
                assertEquals("ABSENT", init.path("state").asText());
                assertTrue(init.path("generation_id").isNull());
                assertEquals(0, init.path("revision").asInt());
                assertEquals(0, init.path("fact_watermark").asInt());
                assertEquals(0, init.path("pending_count").asInt());
                assertTrue(init.path("oldest_pending_ms").isNull());

                // 1. FACT 入站并重复投递同一 message_id，只登记一次。
                JsonNode fAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-b1-f1",
                                "2026-12-07T08:00:00Z", "2026-12-07T08:00:01Z", "仓库在西区二号门", null)),
                        TIMEOUT);
                awaitAnalysis(harness, fAck.path("event_id").asText());
                harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-b1-f1",
                                "2026-12-07T08:00:00Z", "2026-12-07T08:00:01Z", "仓库在西区二号门", null)),
                        TIMEOUT);

                // 2. MIXED 入站：登记本条新增陈述。
                String mixedEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-b1-m1",
                                "2026-12-07T08:00:10Z", "2026-12-07T08:00:11Z", "钥匙放在前台，今晚谁值班？", null)),
                        TIMEOUT).path("event_id").asText();
                awaitAnalysis(harness, mixedEv);

                var before = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> n.path("pending_count").asInt() == 2, Duration.ofSeconds(5));
                assertEquals(2, before.get("pending_count").intValue(), "原文去重和混合事实须先完成登记");

                // 3. 来源 REPLACE 修订与私聊跨会话 CITE 授权均影响目标群待整理队列。
                assertEquals("DURABLE", harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-b1-corr",
                                fAck.path("record_id").asText(), 1L, "REPLACE", "仓库改在西区三号门", "门牌更新")),
                        TIMEOUT).path("state").asText());

                JsonNode privateAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-b1-priv",
                                "2026-12-07T08:00:20Z", "2026-12-07T08:00:21Z", "私聊备忘：备用发电机满油", null)),
                        TIMEOUT);
                awaitAnalysis(harness, privateAck.get("event_id").asText());
                String privRec = privateAck.get("record_id").asText();
                assertEquals("DURABLE", harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        grantNode("cmd-b1-grant", privRec, 1L, groupConversationId(ALLOWED_GROUP_ID),
                                "CITE", "同步至群", "2026-12-07T08:00:25Z")),
                        TIMEOUT).path("state").asText());

                JsonNode after = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> n.path("pending_count").asInt() >= 4, Duration.ofSeconds(8));
                assertEquals(4, after.path("pending_count").asInt(),
                        "FACT(去重后1) + MIXED(1) + REPLACE(1) + 跨会话GRANT(1) 应正好登记 4 条待办");
                assertFalse(after.path("oldest_pending_ms").isNull(), "有待办时 oldest_pending_ms 不得为 null");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：纯 {@code QUESTION} 消息、重复 {@code wiki_status} 查询均不得产生新事实条目；
     * 白名单外受众调用 {@code wiki_status} 必须返回阶段一的 {@code ignored}，绝不泄露其他受众信息。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void ignoresQuestionsStatusQueriesAndOutOfWhitelistAudiences(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            cloud.setClassification("今晚谁值班？", "QUESTION", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-b1-q1",
                                "2026-12-07T08:10:00Z", "2026-12-07T08:10:01Z", "今晚谁值班？", null)),
                        TIMEOUT).path("event_id").asText();
                awaitAnalysis(harness, qEv);

                // 连续多次查询 wiki_status，核验 pending_count 仍为 0 且状态查询不制造事实。
                for (int i = 0; i < 3; i++) {
                    JsonNode st = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                    assertEquals("ABSENT", st.path("state").asText());
                    assertEquals(0, st.path("pending_count").asInt(), "纯 QUESTION 与状态查询均不得增加 pending_count");
                    assertTrue(st.path("oldest_pending_ms").isNull());
                }

                // 白名单外群号查询 wiki_status 须返回 ignored，不得泄露任何受众字段。
                JsonNode unallowed = harness.sendAndReadJson(wikiStatusJson("group", "999999999"), TIMEOUT);
                assertEquals("ignored", unallowed.path("type").asText(), "名单外受众的 wiki_status 必须返回 ignored");
                assertFalse(unallowed.has("fact_watermark"), "ignored 响应不得泄露受众水位信息");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
