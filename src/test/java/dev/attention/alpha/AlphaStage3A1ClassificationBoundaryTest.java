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
 * 阶段 3A 契约 A1：消息按含义归类为 {@code FACT}、{@code QUESTION}、{@code MIXED}，
 * 固定提问边界（后到独立消息不得倒灌），以及归类失败按模型协议重试且不重复入账。
 */
class AlphaStage3A1ClassificationBoundaryTest {

    /**
     * 正例：{@code FACT} 仅登记事实不产生答复；{@code MIXED} 先按 {@code fact_spans} 登记本条新增陈述再回答，
     * 且同一原文不因拆句重复 POST {@code /v2/ingest}；提问之后到达的独立事实不得倒灌进当前问题。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void classifiesFactQuestionMixedAndPreventsLaterFactBleeding(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            // 预设三条消息的归类：纯事实、混合句（前 10 码点为新增陈述）、后到的独立事实。
            cloud.setClassification("周三例会改到十点", "FACT", List.of());
            cloud.setClassification("我刚把投影仪借走了，例会改到几点了？", "MIXED", List.of(new int[]{0, 9}));
            cloud.setClassification("最新变更：例会取消", "FACT", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                // 1. 纯 FACT 入站：仅登记事实，不得触发问答回复。
                String factEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a1-fact",
                                "2026-12-07T09:00:00Z", "2026-12-07T09:00:01Z", "周三例会改到十点", null)),
                        TIMEOUT).path("event_id").asText();
                JsonNode factDone = pollProgress(harness, factEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", factDone.path("state").asText());
                assertEquals("empty", harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText(), "纯 FACT 消息不得生成出站问答回复");

                // 2. MIXED 入站：应先登记新增陈述，再基于先于本问及本条新增事实作答，且不因拆句重复 POST /v2/ingest。
                String mixedText = "我刚把投影仪借走了，例会改到几点了？";
                JsonNode mixedAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a1-mixed",
                                "2026-12-07T09:01:00Z", "2026-12-07T09:01:01Z", mixedText, null)),
                        TIMEOUT);
                String mixedEv = mixedAck.path("event_id").asText();
                String mixedRec = mixedAck.path("record_id").asText();

                // 3. 紧随其后投递一条独立 FACT，验证其不得倒灌进入已入站的 MIXED 问题。
                String laterRec = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100003", "m-a1-later",
                                "2026-12-07T09:01:05Z", "2026-12-07T09:01:06Z", "最新变更：例会取消", null)),
                        TIMEOUT).path("record_id").asText();

                JsonNode mixedDone = pollProgress(harness, mixedEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", mixedDone.path("state").asText());

                // 同一 MIXED 原文只能入账一次，不得因拆出 fact_spans 再次 POST /v2/ingest。
                long mixedIngests = mem.ingestRequests().stream()
                        .filter(r -> mixedText.equals(r.body().path("content").asText()))
                        .count();
                assertEquals(1L, mixedIngests, "MIXED 原文不得因拆句重复 POST /v2/ingest");

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", send.path("type").asText());
                assertFalse(send.path("source_refs").toString().contains(laterRec),
                        "提问之后到达的独立事实不得倒灌进当前问题的引文集合");
                assertFalse(send.path("content").asText().contains("例会取消"),
                        "提问之后到达的独立事实不得倒灌进当前答复正文");
                assertNotNull(mixedRec);

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：模型在归类阶段返回非法 JSON / 越界 {@code fact_spans} 时，必须保留待处理并按协议纠错重试，
     * 不得把未经检查的输入静默计为已整理，也不得重复 POST {@code /v2/ingest}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void retriesMalformedClassificationAndNeverMarksUncheckedInputOrganized(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            // 首次归类沿用阶段二正式 scores 协议外层，但故意返回越界倒置的 fact_spans，随后恢复合法归类。
            java.util.concurrent.atomic.AtomicBoolean injectedBadSpans = new java.util.concurrent.atomic.AtomicBoolean(false);
            cloud.setHandler("score_batch", payload -> {
                JsonNode candidates = payload.path("input").has("candidates")
                        ? payload.path("input").path("candidates")
                        : payload.path("input").path("targets");
                String evId = candidates.isArray() && !candidates.isEmpty()
                        ? candidates.get(0).path("eventId").asText(candidates.get(0).path("id").asText("bad"))
                        : "bad";
                if (injectedBadSpans.compareAndSet(false, true)) {
                    return "{\"scores\":[{\"eventId\":\"" + evId + "\",\"id\":\"" + evId + "\","
                            + "\"baseImportance\":80,\"baseUrgency\":80,\"importanceRatePerMin\":0.0,"
                            + "\"urgencyRatePerMin\":0.0,\"validMinutes\":10,\"rationale\":\"bad-spans\","
                            + "\"classification\":\"MIXED\",\"fact_spans\":[[999,1]]}]}";
                }
                return "{\"scores\":[{\"eventId\":\"" + evId + "\",\"id\":\"" + evId + "\","
                        + "\"baseImportance\":85,\"baseUrgency\":85,\"importanceRatePerMin\":0.0,"
                        + "\"urgencyRatePerMin\":0.0,\"validMinutes\":10,\"rationale\":\"repaired\","
                        + "\"classification\":\"QUESTION\"}]}";
            });

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a1-badcls",
                                "2026-12-07T09:05:00Z", "2026-12-07T09:05:01Z", "周五团建去哪？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                // 应观测到至少 2 次 score_batch 调用（首次非法 + 协议修复重试）。
                assertTrue(cloud.callsFor("score_batch").size() >= 2,
                        "归类返回非法格式时须触发模型协议重试，而不是静默放行");
                assertEquals(1L, mem.ingestRequests().size(), "归类重试期间不得重复 POST /v2/ingest");

                // 纯 QUESTION 纠错完成后不得推进事实待办计数（显式核对 type=result 与字段存在，防止缺字段假绿）。
                JsonNode status = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("result", status.path("type").asText(), "wiki_status 必须返回 type=result");
                assertTrue(status.has("pending_count"), "wiki_status 必须显式包含 pending_count 字段");
                assertEquals(0, status.path("pending_count").asInt(), "纯 QUESTION 不得获得独立事实序号或待办计数");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 正反例（e48de65 契约补丁）：{@code scoreProtocolVersion=3} 下，普通消息归类为 {@code TASK} 时
     * 走原评分→执行→入队路径且不登记事实、不推进事实水位；若 v3 评分漏报 {@code classification}，
     * 须触发同分支有界评分修复而非把缺字段普通消息误判为任务。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void executesTaskWithoutFactRegistrationAndRepairsMissingClassificationInV3(@TempDir Path tempDir)
            throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            java.util.concurrent.atomic.AtomicBoolean omittedOnce = new java.util.concurrent.atomic.AtomicBoolean(false);
            cloud.setHandler("score_batch", payload -> {
                JsonNode candidates = payload.path("input").has("candidates")
                        ? payload.path("input").path("candidates")
                        : payload.path("input").path("targets");
                String evId = candidates.isArray() && !candidates.isEmpty()
                        ? candidates.get(0).path("eventId").asText(candidates.get(0).path("id").asText("ev"))
                        : "ev";
                // 首次故意漏报 classification，核验 v3 协议拒绝并进入修复；修复后返回合法 TASK。
                if (omittedOnce.compareAndSet(false, true)) {
                    return "{\"scores\":[{\"eventId\":\"" + evId + "\",\"id\":\"" + evId + "\","
                            + "\"baseImportance\":80,\"baseUrgency\":80,\"importanceRatePerMin\":0.0,"
                            + "\"urgencyRatePerMin\":0.0,\"validMinutes\":10,\"rationale\":\"missing-cls\"}]}";
                }
                return "{\"scores\":[{\"eventId\":\"" + evId + "\",\"id\":\"" + evId + "\","
                        + "\"baseImportance\":85,\"baseUrgency\":85,\"importanceRatePerMin\":0.0,"
                        + "\"urgencyRatePerMin\":0.0,\"validMinutes\":10,\"rationale\":\"task-ok\","
                        + "\"classification\":\"TASK\",\"fact_spans\":[]}]}";
            });

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                String taskEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a1-task",
                                "2026-12-07T09:08:00Z", "2026-12-07T09:08:01Z", "请安排本周评审", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, taskEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());
                assertTrue(cloud.callsFor("score_batch").size() >= 2,
                        "scoreProtocolVersion=3 漏报 classification 必须触发有界修复");

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", send.path("type").asText(), "归类为 TASK 的普通请求应按原事件键执行并入队");

                JsonNode status = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("result", status.path("type").asText(), "wiki_status 必须返回 type=result");
                assertTrue(status.has("pending_count"), "wiki_status 必须显式包含 pending_count 字段");
                assertEquals(0, status.path("pending_count").asInt(), "纯 TASK 不得登记为事实或推进待办计数");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
