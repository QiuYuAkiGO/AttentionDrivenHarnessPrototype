package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 1 节：Alpha 进程入口、配置校验、ready 输出与凭据不泄露。
 */
class AlphaCliEntryTest {

    @Test
    void startsReadyWithDefaultMockAdapterAndExitsZeroOnEofWithoutLeakingToken(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));
            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                JsonNode ready = harness.readStdoutJson(TIMEOUT);
                assertEquals("ready", ready.path("type").asText());
                assertEquals(CHARACTER_ID, ready.path("character_id").asText());
                assertEquals(server.streamId(), ready.path("stream_id").asText());

                harness.closeStdin();
                assertEquals(0, harness.waitForExit(TIMEOUT));
                assertFalse(harness.stdoutText().contains(TOKEN_VALUE));
                assertFalse(harness.stderrText().contains(TOKEN_VALUE));
            }
        }
    }

    @Test
    void rejectsUnknownConfigKeyWithInvalidConfigFatalAndNoReady(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Map<String, String> props = defaultConfig("state", server.baseUrl());
            props.put("unknownOption", "unexpected");
            Path config = writeConfig(tempDir.resolve("bad.properties"), props);

            try (AlphaProcessHarness harness = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                int exitCode = harness.waitForExit(TIMEOUT);
                assertNotEquals(0, exitCode);
                assertTrue(harness.stdoutLines().isEmpty(), "配置失败时不应输出 ready");
                assertTrue(server.healthRequests().isEmpty(), "配置失败时不应发起握手");

                JsonNode fatal = harness.lastStderrFatalJson();
                assertEquals("fatal", fatal.path("type").asText());
                assertEquals("INVALID_CONFIG", fatal.path("code").asText());
                assertFalse(fatal.path("field").asText().isBlank());
                assertFalse(harness.stderrText().contains(TOKEN_VALUE));
            }
        }
    }
}
