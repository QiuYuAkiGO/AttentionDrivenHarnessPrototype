package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3ATestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3A 契约 A5：最终答复仅引用获准的一手原文 {@code record_id@revision}，
 * 以及入队前重核并发撤回/撤权、拦截失效旧结论并防止撤回正文流出。
 */
class AlphaStage3A5ReplyAndConcurrentChangeTest {

    /**
     * 正例：执行阶段仅接收获准的当前一手证据，{@code next_send} 返回的 {@code source_refs} 全部为
     * 有效的原文 {@code record_id} 与精确 {@code revision}，且模型伪造的非一手引用不得混入。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void emitsOnlyVerifiedPrimarySourceRefsInFinalReply(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("发版窗口定在周六凌晨两点", "FACT", List.of());
            cloud.setClassification("发版窗口是几点？", "QUESTION", List.of());

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode factAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a5-fact",
                                "2026-12-07T10:00:00Z", "2026-12-07T10:00:01Z", "发版窗口定在周六凌晨两点", null)),
                        TIMEOUT);
                String factRec = factAck.path("record_id").asText();
                pollProgress(harness, factAck.path("event_id").asText(),
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                // 首次 execute 故意夹带伪造引用，验证 Harness 严格拒绝整次非法输出并触发重试；重试时返回合法一手原文 ref。
                String bogusId = "a".repeat(64);
                java.util.concurrent.atomic.AtomicBoolean injectedBogus = new java.util.concurrent.atomic.AtomicBoolean(false);
                cloud.setHandler("execute", payload -> {
                    JsonNode target = payload.path("input").has("target")
                            ? payload.path("input").path("target")
                            : payload.path("input").path("focus");
                    String eventId = target.has("eventId")
                            ? target.path("eventId").asText()
                            : target.path("id").asText("");
                    if (injectedBogus.compareAndSet(false, true)) {
                        return "{\"eventId\":\"" + eventId + "\",\"kind\":\"notify\",\"index\":0,"
                                + "\"value\":\"周六凌晨两点发版\",\"checkpoint\":\"notified\","
                                + "\"source_refs\":[{\"record_id\":\"" + factRec + "\",\"revision\":1},"
                                + "{\"record_id\":\"" + bogusId + "\",\"revision\":1}]}";
                    }
                    return "{\"eventId\":\"" + eventId + "\",\"kind\":\"notify\",\"index\":0,"
                            + "\"value\":\"周六凌晨两点发版\",\"checkpoint\":\"notified\","
                            + "\"source_refs\":[{\"record_id\":\"" + factRec + "\",\"revision\":1}]}";
                });

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a5-q",
                                "2026-12-07T10:01:00Z", "2026-12-07T10:01:01Z", "发版窗口是几点？", null)),
                        TIMEOUT).path("event_id").asText();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("send", send.path("type").asText());
                assertTrue(send.path("source_refs").toString().contains(factRec), "应包含经核验的一手原文引用");
                assertFalse(send.path("source_refs").toString().contains(bogusId), "未经核验或非一手引用不得进入出站 source_refs");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：在答复提交入队前，所依赖的一手原文被 {@code RETRACT} 撤回，入队前重核必须拦下旧结论，
     * 不得把已撤回的旧正文或失效引用交付出去。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void blocksStaleConclusionWhenCitedSourceIsRetractedBeforeEnqueue(@TempDir Path tempDir) throws Exception {
        try (Stage3AMockMemoryV2Server mem = new Stage3AMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3AMockCloudServer cloud = new Stage3AMockCloudServer()) {
            cloud.setClassification("临时口令是 RED-999", "FACT", List.of());
            cloud.setClassification("临时口令是什么？", "QUESTION", List.of());

            CountDownLatch executeEntered = new CountDownLatch(1);
            CountDownLatch releaseExecute = new CountDownLatch(1);

            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3AConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString(), null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode factAck = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-a5-ret-fact",
                                "2026-12-07T10:10:00Z", "2026-12-07T10:10:01Z", "临时口令是 RED-999", null)),
                        TIMEOUT);
                String factRec = factAck.path("record_id").asText();
                pollProgress(harness, factAck.path("event_id").asText(),
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(10));

                // 首次 execute 阻塞期间由作者撤回该原文，放行后返回旧口令；被入队前重核拦截重评估后返回无有效依据答复。
                java.util.concurrent.atomic.AtomicBoolean emittedStale = new java.util.concurrent.atomic.AtomicBoolean(false);
                cloud.setHandler("execute", payload -> {
                    JsonNode target = payload.path("input").has("target")
                            ? payload.path("input").path("target")
                            : payload.path("input").path("focus");
                    String eventId = target.has("eventId")
                            ? target.path("eventId").asText()
                            : target.path("id").asText("");
                    if (emittedStale.compareAndSet(false, true)) {
                        executeEntered.countDown();
                        try {
                            releaseExecute.await(10, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                        return "{\"eventId\":\"" + eventId + "\",\"kind\":\"notify\",\"index\":0,"
                                + "\"value\":\"临时口令是 RED-999\",\"checkpoint\":\"notified\","
                                + "\"source_refs\":[{\"record_id\":\"" + factRec + "\",\"revision\":1}]}";
                    }
                    return "{\"eventId\":\"" + eventId + "\",\"kind\":\"notify\",\"index\":0,"
                            + "\"value\":\"当前无有效依据可确认临时口令\",\"checkpoint\":\"notified\","
                            + "\"source_refs\":[]}";
                });

                String qEv = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-a5-ret-q",
                                "2026-12-07T10:11:00Z", "2026-12-07T10:11:01Z", "临时口令是什么？", null)),
                        TIMEOUT).path("event_id").asText();

                assertTrue(executeEntered.await(10, TimeUnit.SECONDS), "应已进入 execute 阶段");
                // 在入队前提交 RETRACT 撤回该来源。
                JsonNode corr = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(
                        correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-a5-ret",
                                factRec, 1L, "RETRACT", null, "口令作废")),
                        TIMEOUT);
                assertEquals("DURABLE", corr.path("state").asText());
                releaseExecute.countDown();

                JsonNode done = pollProgress(harness, qEv,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());

                JsonNode send = harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                if ("send".equals(send.path("type").asText())) {
                    assertFalse(send.path("content").asText().contains("RED-999"),
                            "入队前已被撤回的旧正文绝不得通过旧结论流出");
                    assertFalse(send.path("source_refs").toString().contains(factRec),
                            "已撤回来源不得留在出站 source_refs 中");
                }

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
