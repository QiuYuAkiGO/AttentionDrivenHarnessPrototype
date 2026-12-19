package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static dev.attention.alpha.AlphaTestSupport.*;
import static dev.attention.alpha.Stage2TestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 单 MASTER 过渡契约第 4 节（Alpha 侧）：由旧版基线进程（{@code f23d772}）经正式入口留下含
 * {@code ROUTER}/{@code ORCHESTRATOR} 的本地账本，再由新版进程打开原数据目录验证恢复、重投与同键异内容冲突。
 */
class AlphaMasterLegacyLedgerRecoveryTest {

    private static final String LEGACY_COMMIT = "f23d772";
    private static volatile String cachedLegacyClasspath;

    /**
     * 正例：旧版进程留下待写 {@code ROUTER} 入账、待写 {@code ORCHESTRATOR} 授权与已落账记录；
     * 升级后新版进程打开同一数据目录，应先对账再以 {@code MASTER} 重投待写项，已落账项保持原回执不重发，
     * 且同键同内容重投不产生冲突。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void recoversLegacyRouterAndOrchestratorPendingRequestsAsMasterAndKeepsDurable(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            String grpConv = groupConversationId(ALLOWED_GROUP_ID);
            String prvConv = privateConversationId(ALLOWED_PRIVATE_PEER_ID);
            String pendingIngestEventId = MockMemoryV2Server.computeEventId(grpConv, "m-leg-pend");
            String durableSrcEventId = MockMemoryV2Server.computeEventId(prvConv, "m-leg-dur");
            String pendingGrantEventId = computeCommandEventId(prvConv, "cmd-leg-grant");

            // 第一阶段（旧版 f23d772）：制造一条 PENDING 入账、一条 DURABLE 私聊原文及一条 PENDING 授权。
            mem.failNextPost(pendingIngestEventId, 503, "{\"code\":\"STORAGE_UNAVAILABLE\"}");
            mem.setReceipt503(pendingIngestEventId, true);
            mem.failNextPost(pendingGrantEventId, 503, "{\"code\":\"STORAGE_UNAVAILABLE\"}");
            mem.setReceipt503(pendingGrantEventId, true);

            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            JsonNode durableSrc;
            try (AlphaProcessHarness legacy = startLegacyAlpha(cfg, tempDir, stage2Env())) {
                assertEquals("ready", legacy.readStdoutJson(TIMEOUT).path("type").asText());

                ObjectNode pendMsg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-leg-pend",
                        "2026-12-07T07:00:00Z", "2026-12-07T07:00:01Z", "旧账本待写入账", null);
                assertEquals("PENDING", legacy.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(pendMsg), TIMEOUT).path("state").asText());

                ObjectNode durMsg = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-leg-dur",
                        "2026-12-07T07:00:02Z", "2026-12-07T07:00:03Z", "旧账本已落账私聊", null);
                durableSrc = legacy.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(durMsg), TIMEOUT);
                assertEquals("DURABLE", durableSrc.path("state").asText());

                ObjectNode pendGrant = grantNode("cmd-leg-grant", durableSrc.path("record_id").asText(), 1L,
                        grpConv, "CITE", "旧账本待写授权", "2026-12-07T07:00:05Z");
                assertEquals("PENDING", legacy.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(pendGrant), TIMEOUT).path("state").asText());

                // 确认旧版进程确实发出了历史角色 ROUTER 与 ORCHESTRATOR，证明测试输入为真实旧账本。
                assertTrue(mem.ingestRequests().stream()
                        .anyMatch(r -> "ROUTER".equals(r.body().path("context").path("role").asText())));
                assertTrue(mem.grantRequests().stream()
                        .anyMatch(r -> "ORCHESTRATOR".equals(r.body().path("context").path("role").asText())));

                legacy.closeStdin();
                assertEquals(0, legacy.waitForExit(TIMEOUT));
            }

            // 第二阶段（配套新版）：服务端切换为严格单 MASTER 模式并恢复正常响应。
            mem.setReceipt503(pendingIngestEventId, false);
            mem.setReceipt503(pendingGrantEventId, false);
            mem.clearRequestLogs();
            mem.setStrictMasterRole(true);

            try (AlphaProcessHarness upgraded = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", upgraded.readStdoutJson(TIMEOUT).path("type").asText());

                JsonNode recIngest = pollStatus(upgraded, pendingIngestEventId,
                        n -> "DURABLE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                assertNotNull(recIngest);
                assertEquals("DURABLE", recIngest.path("state").asText());

                JsonNode recGrant = pollStatus(upgraded, pendingGrantEventId,
                        n -> "DURABLE".equals(n.path("state").asText()), Duration.ofSeconds(10));
                assertNotNull(recGrant);
                assertEquals("DURABLE", recGrant.path("state").asText());
                assertFalse(recGrant.path("grant_id").asText().isBlank());

                // 核验升级后重投的两条待写请求均已迁移为 MASTER，且保留各自的凭据边界与原业务字段。
                var retriedIngest = mem.ingestRequests().stream()
                        .filter(r -> pendingIngestEventId.equals(r.body().path("event_id").asText()))
                        .findFirst()
                        .orElseThrow();
                assertEquals("Bearer " + TOKEN_VALUE, retriedIngest.auth());
                assertEquals("MASTER", retriedIngest.body().path("context").path("role").asText());
                assertEquals("旧账本待写入账", retriedIngest.body().path("content").asText());

                var retriedGrant = mem.grantRequests().stream()
                        .filter(r -> pendingGrantEventId.equals(r.body().path("event_id").asText()))
                        .findFirst()
                        .orElseThrow();
                assertEquals("Bearer " + GRANT_TOKEN_VALUE, retriedGrant.auth());
                assertEquals("MASTER", retriedGrant.body().path("context").path("role").asText());

                // 已 DURABLE 的历史记录沿用原回执、不重发，且同键同内容重投仍直接返回原 DURABLE 回执。
                assertTrue(mem.ingestRequests().stream()
                        .noneMatch(r -> durableSrcEventId.equals(r.body().path("event_id").asText())));
                ObjectNode sameRetry = receiveNode("private", ALLOWED_PRIVATE_PEER_ID, ALLOWED_PRIVATE_PEER_ID, "m-leg-dur",
                        "2026-12-07T07:00:02Z", "2026-12-07T07:05:00Z", "旧账本已落账私聊", null);
                JsonNode retryResp = upgraded.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(sameRetry), TIMEOUT);
                assertEquals("DURABLE", retryResp.path("state").asText());
                assertEquals(durableSrc.path("record_id").asText(), retryResp.path("record_id").asText());
                assertEquals(durableSrc.path("seq").asLong(), retryResp.path("seq").asLong());

                upgraded.closeStdin();
                assertEquals(0, upgraded.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 反例：新版进程打开旧版进程留下的已落账数据目录后，若以同一事件键提交不同正文内容，
     * 仍须判为 {@code CONFLICT} 并保留原回执与 {@code conflict_seen:true}，不得把业务载荷差异当作角色迁移放行。
     *
     * @param tempDir JUnit 临时工作目录
     * @throws Exception 进程或网络异常
     */
    @Test
    void detectsBusinessPayloadConflictOnLegacyDurableEventKeyAfterUpgrade(@TempDir Path tempDir) throws Exception {
        try (Stage2MockMemoryV2Server mem = new Stage2MockMemoryV2Server(TOKEN_VALUE, GRANT_TOKEN_VALUE, CHARACTER_ID)) {
            Path cfg = writeConfig(tempDir.resolve("alpha.properties"),
                    stage2Config("state", mem.baseUrl(), "mock", null));
            String grpConv = groupConversationId(ALLOWED_GROUP_ID);
            String eventId = MockMemoryV2Server.computeEventId(grpConv, "m-leg-conflict");
            JsonNode original;

            try (AlphaProcessHarness legacy = startLegacyAlpha(cfg, tempDir, stage2Env())) {
                assertEquals("ready", legacy.readStdoutJson(TIMEOUT).path("type").asText());
                ObjectNode msg = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-leg-conflict",
                        "2026-12-07T07:10:00Z", "2026-12-07T07:10:01Z", "旧账本原始正文", null);
                original = legacy.sendAndReadJson(AlphaProcessHarness.MAPPER.writeValueAsString(msg), TIMEOUT);
                assertEquals("DURABLE", original.path("state").asText());
                legacy.closeStdin();
                assertEquals(0, legacy.waitForExit(TIMEOUT));
            }

            mem.clearRequestLogs();
            mem.setStrictMasterRole(true);

            try (AlphaProcessHarness upgraded = AlphaProcessHarness.start(cfg, tempDir, stage2Env())) {
                assertEquals("ready", upgraded.readStdoutJson(TIMEOUT).path("type").asText());

                // 仅改动正文内容而复用同一事件键，应被判为 CONFLICT 且不得向 Memory 重发。
                ObjectNode mutated = receiveNode("group", ALLOWED_GROUP_ID, "100001", "m-leg-conflict",
                        "2026-12-07T07:10:00Z", "2026-12-07T07:11:00Z", "篡改后的正文", null);
                JsonNode conflictResp = upgraded.sendAndReadJson(
                        AlphaProcessHarness.MAPPER.writeValueAsString(mutated), TIMEOUT);
                assertEquals("CONFLICT", conflictResp.path("state").asText());
                assertTrue(mem.ingestRequests().isEmpty(), "同键异内容碰撞不得向 Memory 发出覆盖写请求");

                JsonNode status = upgraded.sendAndReadJson(statusJson(eventId), TIMEOUT);
                assertEquals("DURABLE", status.path("state").asText());
                assertEquals(original.path("record_id").asText(), status.path("record_id").asText());
                assertTrue(status.path("conflict_seen").asBoolean());

                upgraded.closeStdin();
                assertEquals(0, upgraded.waitForExit(TIMEOUT));
            }
        }
    }

    /**
     * 启动升级前的历史基线进程（优先使用系统属性 {@code alpha.legacy.jar}，否则从 git 提交 {@code f23d772} 编译缓存）。
     *
     * @param configPath       配置文件路径
     * @param workingDirectory 工作目录
     * @param envOverrides     环境变量覆盖表
     * @return 启动后的历史基线进程夹具
     * @throws Exception 编译或进程启动失败时抛出
     */
    private static AlphaProcessHarness startLegacyAlpha(
            Path configPath,
            Path workingDirectory,
            Map<String, String> envOverrides) throws Exception {
        // 旧版不认识新版的必填协议键。升级时复用账本，分别使用各自版本的配置。
        var legacyLines = Files.readAllLines(configPath).stream()
                .filter(line -> !line.startsWith("interactionProtocol=")).toList();
        configPath = Files.write(workingDirectory.resolve("legacy.properties"), legacyLines);
        String legacyJar = System.getProperty("alpha.legacy.jar");
        if (legacyJar != null && !legacyJar.isBlank()) {
            return AlphaProcessHarness.startExplicit(legacyJar, true, configPath, workingDirectory, envOverrides);
        }
        return AlphaProcessHarness.startExplicit(ensureLegacyClasspath(), false, configPath, workingDirectory, envOverrides);
    }

    /**
     * 通过 {@code git archive f23d772 src/main} 与 {@code javac} 构建并缓存历史基线类路径，全程不依赖内部存储格式。
     *
     * @return 历史基线完整类路径（历史类目录位于最前，后接当前依赖 JAR）
     * @throws Exception 归档或编译失败时抛出
     */
    private static synchronized String ensureLegacyClasspath() throws Exception {
        if (cachedLegacyClasspath != null) {
            return cachedLegacyClasspath;
        }
        Path repoRoot = Path.of("").toAbsolutePath();
        Path baseDir = repoRoot.resolve("target").resolve("legacy-baseline").resolve(LEGACY_COMMIT);
        Path srcDir = baseDir.resolve("src");
        Path classesDir = baseDir.resolve("classes");
        Path marker = baseDir.resolve(".compiled");

        // 过滤掉当前编译产物目录，仅保留第三方依赖 JAR 与历史类目录组合，确保执行真实 f23d772 字节码。
        String depClasspath = Arrays.stream(System.getProperty("java.class.path").split(File.pathSeparator))
                .filter(entry -> !entry.isBlank())
                .filter(entry -> !Path.of(entry).toAbsolutePath().startsWith(repoRoot.resolve("target")))
                .collect(Collectors.joining(File.pathSeparator));

        if (!Files.exists(marker)) {
            Files.createDirectories(srcDir);
            Files.createDirectories(classesDir);

            // 将历史提交的 src/main 导出到独立目录后用当前 JDK 编译。
            Path archive = baseDir.resolve("baseline.zip");
            Process export = new ProcessBuilder("git", "archive", "--format=zip",
                    "--output=" + archive, LEGACY_COMMIT, "src/main").inheritIO().start();
            assertEquals(0, export.waitFor(), "导出历史提交 " + LEGACY_COMMIT + " 失败");
            String jar = Path.of(System.getProperty("java.home"), "bin", "jar").toString();
            Process extract = new ProcessBuilder(jar, "xf", archive.toString())
                    .directory(srcDir.toFile()).inheritIO().start();
            assertEquals(0, extract.waitFor(), "解压历史基线失败");

            List<String> javaFiles;
            try (Stream<Path> walk = Files.walk(srcDir.resolve("src/main/java"))) {
                javaFiles = walk.filter(p -> p.toString().endsWith(".java"))
                        .map(Path::toAbsolutePath)
                        .map(Path::toString)
                        .toList();
            }
            assertFalse(javaFiles.isEmpty(), "未在历史基线中找到 Java 源文件");

            String javacBin = Path.of(System.getProperty("java.home"), "bin", "javac").toString();
            List<String> cmd = new ArrayList<>();
            cmd.add(javacBin);
            cmd.add("-encoding");
            cmd.add("UTF-8");
            cmd.add("-cp");
            cmd.add(depClasspath);
            cmd.add("-d");
            cmd.add(classesDir.toAbsolutePath().toString());
            cmd.addAll(javaFiles);

            Process compile = new ProcessBuilder(cmd).inheritIO().start();
            assertEquals(0, compile.waitFor(), "编译历史基线 " + LEGACY_COMMIT + " 失败");
            Files.writeString(marker, LEGACY_COMMIT);
        }

        cachedLegacyClasspath = classesDir.toAbsolutePath() + File.pathSeparator
                + srcDir.resolve("src/main/resources") + File.pathSeparator + depClasspath;
        return cachedLegacyClasspath;
    }
}
