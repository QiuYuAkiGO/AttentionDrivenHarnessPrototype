package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 7：清单顺序步骤提交、显式催办附着与有状态重启不重复执行。
 */
class AlphaStage2RelatedNudgeChecklistTest {

    /**
     * 正例：checklist 按 0..n-1 顺序提交 append 动作键、纯 nudge 附着目标，重启后保持 DONE 不重复执行。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void commitsChecklistStepsInOrderAttachesNudgeAndDoesNotDuplicateOnRestart(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            String checklistId;
            String nudgeId;
            try (AlphaProcessHarness run1 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run1.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode list = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-chk-1",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "开业核对清单", null);
                ObjectNode listAtt = list.putObject("attention");
                listAtt.put("type", "checklist");
                listAtt.putArray("items").add("核对名单").add("发送通知");
                checklistId = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(list), TIMEOUT)
                        .path("event_id").asText();

                // 发送指向同一会话原任务的纯 nudge，核验附着语义。
                ObjectNode nudge = receiveNode("group", ALLOWED_GROUP_ID, "100002", "m-ndg-1",
                        "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "催一下进度", null);
                ObjectNode ndgAtt = nudge.putObject("attention");
                ndgAtt.put("type", "nudge");
                ndgAtt.putArray("relatedIds").add(checklistId);
                nudgeId = run1.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(nudge), TIMEOUT)
                        .path("event_id").asText();

                JsonNode done = pollProgress(run1, checklistId,
                        n -> "DONE".equals(n.path("state").asText()), Duration.ofSeconds(12));
                assertEquals("DONE", done.path("state").asText());
                assertEquals(2, done.path("committed_count").asInt());
                JsonNode actions = done.path("actions");
                assertEquals(2, actions.size());
                assertEquals(checklistId + "/item:0", actions.get(0).path("action_key").asText());
                assertEquals("append", actions.get(0).path("kind").asText());
                assertEquals(0, actions.get(0).path("index").asInt());
                assertEquals(checklistId + "/item:1", actions.get(1).path("action_key").asText());
                assertEquals(1, actions.get(1).path("index").asInt());

                JsonNode nudgeProg = pollProgress(run1, nudgeId,
                        n -> "ATTACHED".equals(n.path("state").asText()), Duration.ofSeconds(8));
                assertEquals("ATTACHED", nudgeProg.path("state").asText());

                run1.closeStdin();
                assertEquals(0, run1.waitForExit(TIMEOUT));
            }

            // 同目录重启后，已完成的 checklist 不得重复提交步骤。
            try (AlphaProcessHarness run2 = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", run2.readStdoutJson(TIMEOUT).path("type").asText());
                JsonNode after = run2.sendAndReadJson(progressJson(checklistId), TIMEOUT);
                assertEquals("DONE", after.path("state").asText());
                assertEquals(2, after.path("committed_count").asInt());
                assertEquals(2, after.path("actions").size());
                run2.closeStdin();
                assertEquals(0, run2.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：不存在的 relatedIds 或空的 checklist items 在入口报 INVALID_INPUT，不得落账或入队。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void rejectsUnknownRelatedIdsAndEmptyChecklistItemsWithInvalidInput(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode badNudge = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-bad-ndg",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "关联未知事件", null);
                ObjectNode ndgAtt = badNudge.putObject("attention");
                ndgAtt.put("type", "nudge");
                ndgAtt.putArray("relatedIds").add("msg:" + "a".repeat(64));
                JsonNode err1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(badNudge), TIMEOUT);
                assertEquals("error", err1.path("type").asText());
                assertEquals("INVALID_INPUT", err1.path("code").asText());

                ObjectNode emptyList = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-bad-chk",
                        "2026-12-07T04:00:02Z", "2026-12-07T04:00:03Z", "空清单", null);
                ObjectNode chkAtt = emptyList.putObject("attention");
                chkAtt.put("type", "checklist");
                chkAtt.putArray("items");
                JsonNode err2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(emptyList), TIMEOUT);
                assertEquals("error", err2.path("type").asText());
                assertEquals("INVALID_INPUT", err2.path("code").asText());

                assertEquals("empty", harness.sendAndReadJson(nextSendJson("group", ALLOWED_GROUP_ID), TIMEOUT)
                        .path("type").asText());
                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
