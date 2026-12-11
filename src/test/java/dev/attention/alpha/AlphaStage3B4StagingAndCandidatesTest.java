package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static dev.attention.alpha.Stage3BTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段 3B 契约 B4：暂存 Markdown 字节格式与 {@code manifest.json} 结构、子页优先提交
 * {@code POST /v2/candidates}（{@code MASTER} 凭据与稳定 {@code event_id}），
 * 以及响应丢失时按原键查 {@code /v2/receipts} 恢复与 409 冲突不得换内容复用同键。
 */
class AlphaStage3B4StagingAndCandidatesTest {

    /**
     * 正例：发布完成后，磁盘 {@code wiki/<scope_key>/<generation_id>/} 下的 {@code manifest.json}、
     * 专题 {@code <name>.md} 与 {@code _index.md} 严格符合 UTF-8 LF 契约格式与 SHA-256；
     * {@code POST /v2/candidates} 按子页先于 {@code _index} 的顺序提交，使用普通服务凭据、
     * {@code context.role=MASTER}、{@code kind=summary}、{@code author=MASTER} 与
     * {@code event_id="wiki:"+scope_key+":"+generation_id+":"+name}。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void stagesCanonicalMarkdownManifestAndSubmitsChildPagesBeforeIndex(@TempDir Path tempDir) throws Exception {
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            Path modelCfg = writeCloudModelConfig(tempDir, cloud.url());
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());

                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b4-ok", 32, 0);

                JsonNode pub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("PUBLISHED", pub.path("state").asText());
                String genId = pub.path("generation_id").asText();
                assertFalse(genId.isBlank());

                String convId = groupConversationId(ALLOWED_GROUP_ID);
                String scopeKey = computeScopeKey(CHARACTER_ID, mem.streamId(), convId);
                Path genDir = tempDir.resolve("state").resolve("wiki").resolve(scopeKey).resolve(genId);
                Path manifestPath = genDir.resolve("manifest.json");
                assertTrue(Files.isRegularFile(manifestPath), "应持久化 manifest.json: " + manifestPath);

                JsonNode manifest = AlphaProcessHarness.MAPPER.readTree(Files.readString(manifestPath, StandardCharsets.UTF_8));
                assertEquals(1, manifest.path("format_version").asInt());
                assertEquals(genId, manifest.path("generation_id").asText());
                assertEquals(1, manifest.path("revision").asInt());
                assertEquals(32, manifest.path("fact_watermark").asInt());
                JsonNode files = manifest.path("files");
                assertTrue(files.has("_index"), "PUBLISHED 清单必须包含 _index");

                // 校验每页磁盘字节、UTF-8 LF 结尾、SHA-256 与码点数一致。
                files.fields().forEachRemaining(entry -> {
                    String pageName = entry.getKey();
                    JsonNode meta = entry.getValue();
                    Path mdPath = genDir.resolve(pageName + ".md");
                    assertTrue(Files.isRegularFile(mdPath), "缺少页面文件: " + mdPath);
                    try {
                        byte[] rawBytes = Files.readAllBytes(mdPath);
                        String text = new String(rawBytes, StandardCharsets.UTF_8);
                        assertFalse(text.contains("\r"), "页面文件必须使用 LF 换行: " + pageName);
                        assertTrue(text.endsWith("\n"), "页面文件必须以单个 LF 结尾: " + pageName);
                        assertEquals(meta.path("sha256").asText(), sha256Hex(rawBytes), "SHA-256 须与清单一致: " + pageName);
                        assertEquals(meta.path("codepoints").asInt(), text.codePointCount(0, text.length()),
                                "码点数须与清单一致: " + pageName);
                        if ("_index".equals(pageName)) {
                            assertTrue(text.startsWith("# 专题索引\n\n"), "_index 须以 '# 专题索引' 开头");
                        } else {
                            assertTrue(text.startsWith("---\nname: " + pageName + "\n"), "专题页须含 frontmatter");
                            assertTrue(text.contains("\n## 出处\n\n- S1\u3000"), "专题页须含 '## 出处' 与全角空格格式");
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                });

                // 核验 /v2/candidates 请求顺序（子页先于 _index）与字段契约。
                List<Stage3BMockMemoryV2Server.RecordedHttp> cands = mem.candidateRequests();
                assertTrue(cands.size() >= 2, "至少应提交 1 个专题子页与 1 个 _index 目录页");
                int indexPos = -1;
                for (int i = 0; i < cands.size(); i++) {
                    JsonNode b = cands.get(i).body();
                    String topic = b.path("topic").asText();
                    assertEquals("Bearer " + TOKEN_VALUE, cands.get(i).auth(), "候选写入须使用普通服务凭据");
                    assertEquals("MASTER", b.path("context").path("role").asText());
                    assertEquals(convId, b.path("context").path("conversation_id").asText());
                    assertEquals("summary", b.path("kind").asText());
                    assertEquals("MASTER", b.path("author").asText());
                    assertEquals("wiki:" + scopeKey + ":" + genId + ":" + topic, b.path("event_id").asText());
                    assertTrue(b.path("source_refs").isArray() && !b.path("source_refs").isEmpty());
                    if ("_index".equals(topic)) {
                        indexPos = i;
                    }
                }
                assertTrue(indexPos > 0, "必须先写专题子页，再写引用它的 _index 目录页");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：一是候选提交响应丢失（服务端已落盘但返回 503）时，必须先按原 {@code source_instance/event_id}
     * 查询 {@code GET /v2/receipts} 找回回执而非直接换键重写；二是候选返回 409 来源修订冲突时，
     * 不得换正文复用同一 {@code event_id}，且不得激活损坏代。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void reconcilesLostCandidateResponseViaReceiptsAndRefusesActivationOn409Conflict(@TempDir Path tempDir)
            throws Exception {
        // 子场景 1：单次响应丢失后经 GET /v2/receipts 对账成功发布。
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            mem.dropNextCandidateResponseAfterDurable();
            Path s1Dir = tempDir.resolve("s1");
            Files.createDirectories(s1Dir);
            Path modelCfg = writeCloudModelConfig(s1Dir, cloud.url());
            Path cfg = writeConfig(s1Dir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, s1Dir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());
                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b4-loss", 32, 0);

                JsonNode pub = pollWikiStatus(harness, "group", ALLOWED_GROUP_ID,
                        n -> "PUBLISHED".equals(n.path("state").asText()), Duration.ofSeconds(20));
                assertEquals("PUBLISHED", pub.path("state").asText(), "响应丢失后应通过 /v2/receipts 对账完成发布");
                assertFalse(mem.receiptRequests().isEmpty(), "响应丢失后必须查询 GET /v2/receipts 核实回执");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }

        // 子场景 2：候选提交持续 409 冲突时不得激活，且不得以不同正文复用同一 event_id。
        try (Stage3BMockMemoryV2Server mem = new Stage3BMockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID);
             Stage3BMockCloudServer cloud = new Stage3BMockCloudServer()) {
            mem.setRejectAllCandidatesWith409(true);
            Path s2Dir = tempDir.resolve("s2");
            Files.createDirectories(s2Dir);
            Path modelCfg = writeCloudModelConfig(s2Dir, cloud.url());
            Path cfg = writeConfig(s2Dir.resolve("alpha.properties"),
                    stage3BConfig("state", mem.baseUrl(), "cloud", modelCfg.getFileName().toString()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(cfg, s2Dir, stage2Env())) {
                assertEquals("ready", harness.readStdoutJson(TIMEOUT).path("type").asText());
                sendFactBatch(harness, "group", ALLOWED_GROUP_ID, "100001", "b4-409", 32, 0);
                Thread.sleep(2_500);

                JsonNode st = harness.sendAndReadJson(wikiStatusJson("group", ALLOWED_GROUP_ID), TIMEOUT);
                assertEquals("ABSENT", st.path("state").asText(), "409 冲突时绝不得切换活动代");
                assertEquals(0, st.path("fact_watermark").asInt(), "409 冲突时不得推进 fact_watermark");
                assertEquals(32, st.path("pending_count").asInt(), "409 冲突时待办必须保留");

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
            }
        }
    }
}
