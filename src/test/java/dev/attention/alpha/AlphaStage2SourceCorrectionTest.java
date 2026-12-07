package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段二契约功能 3：来源会话内的原文更正（REPLACE）与撤回（RETRACT）及旧版本冲突保护。
 */
class AlphaStage2SourceCorrectionTest {

    /**
     * 正例：原发言人在原会话内依次执行 REPLACE 与 RETRACT，校验普通凭据、ROUTER 角色及修订号递增。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void replacesAndRetractsSourceInOriginalConversationIncrementingRevision(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server server = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", server.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode src = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-corr-1",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "旧版事实", null);
                JsonNode ing = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(src), TIMEOUT);
                String recordId = ing.path("record_id").asText();

                ObjectNode replace = correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-c-1",
                        recordId, 1L, "REPLACE", "更正后的事实", "修正错误");
                JsonNode r1 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(replace), TIMEOUT);
                assertEquals("result", r1.path("type").asText());
                assertEquals("correct", r1.path("op").asText());
                assertEquals("DURABLE", r1.path("state").asText());
                assertEquals(recordId, r1.path("record_id").asText());
                assertEquals(2L, r1.path("revision").asLong());

                // 核验发往 /v2/corrections 的请求使用普通服务凭据、ROUTER 角色与预期修订号。
                var httpReq = server.correctionRequests().getFirst();
                assertEquals("Bearer " + TOKEN_VALUE, httpReq.auth());
                assertEquals("ROUTER", httpReq.body().path("context").path("role").asText());
                assertEquals(1L, httpReq.body().path("expected_revision").asLong());
                assertEquals("REPLACE", httpReq.body().path("operation").asText());

                ObjectNode retract = correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-c-2",
                        recordId, 2L, "RETRACT", null, "撤回该条");
                JsonNode r2 = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(retract), TIMEOUT);
                assertEquals("DURABLE", r2.path("state").asText());
                assertEquals(recordId, r2.path("record_id").asText());
                assertEquals(3L, r2.path("revision").asLong());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：携带过时修订号返回 REVISION_CONFLICT 且不得自动升级重试；RETRACT 夹带 content 报 INVALID_INPUT。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void refusesStaleRevisionConflictWithoutAutoRetryAndRejectsContentOnRetract(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server server = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", server.baseUrl(), "mock", null));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode src = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-corr-2",
                        "2026-12-07T04:00:00Z", "2026-12-07T04:00:01Z", "版本一", null);
                String recordId = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(src), TIMEOUT)
                        .path("record_id").asText();

                ObjectNode rep1 = correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-c-3",
                        recordId, 1L, "REPLACE", "版本二", "正常更新");
                assertEquals("DURABLE", harness.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(rep1), TIMEOUT).path("state").asText());

                // 使用已过时的 revision=1 发起新更正，须停在 REFUSED/REVISION_CONFLICT 且仅发一次 HTTP 请求。
                ObjectNode stale = correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-c-4",
                        recordId, 1L, "REPLACE", "过时覆盖", "旧版本冲突");
                JsonNode conflict = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(stale), TIMEOUT);
                assertEquals("REFUSED", conflict.path("state").asText());
                assertEquals("REVISION_CONFLICT", conflict.path("code").asText());
                assertEquals(409, conflict.path("http_status").asInt());
                assertEquals(2, server.correctionRequests().size(), "遇到 REVISION_CONFLICT 不得自动改用新版本号重试");

                // RETRACT 不接受替换字段 content，应在本地入口直接报 INVALID_INPUT。
                ObjectNode badRetract = correctNode("group", ALLOWED_GROUP_ID, "100001", "cmd-c-5",
                        recordId, 2L, "RETRACT", "不允许的替换正文", "非法撤回");
                JsonNode err = harness.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(badRetract), TIMEOUT);
                assertEquals("error", err.path("type").asText());
                assertEquals("INVALID_INPUT", err.path("code").asText());
                assertEquals(2, server.correctionRequests().size());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
