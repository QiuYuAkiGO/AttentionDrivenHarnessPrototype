package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.UUID;

import static dev.attention.alpha.AlphaTestSupport.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 阶段一契约第 2 节：健康握手、普通凭据认证与流身份绑定校验。
 */
class AlphaHealthHandshakeTest {

    @Test
    void handshakesWithBearerTokenAndAllowsRestartWithSameBoundIdentity(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));

            try (AlphaProcessHarness first = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                JsonNode ready = first.readStdoutJson(TIMEOUT);
                assertEquals("ready", ready.path("type").asText());
                assertEquals(server.streamId(), ready.path("stream_id").asText());
                assertEquals(1, server.healthRequests().size());
                assertEquals("Bearer " + TOKEN_VALUE, server.healthRequests().getFirst().authorizationHeader());
                first.closeStdin();
                assertEquals(0, first.waitForExit(TIMEOUT));
            }

            try (AlphaProcessHarness second = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                JsonNode ready = second.readStdoutJson(TIMEOUT);
                assertEquals("ready", ready.path("type").asText());
                assertEquals(CHARACTER_ID, ready.path("character_id").asText());
                assertEquals(server.streamId(), ready.path("stream_id").asText());
                second.closeStdin();
                assertEquals(0, second.waitForExit(TIMEOUT));
            }
        }
    }

    @Test
    void rejectsRestartWhenBoundStreamIdChangesWithIdentityMismatch(@TempDir Path tempDir) throws Exception {
        try (MockMemoryV2Server server = MockMemoryV2Server.startDefault(TOKEN_VALUE, CHARACTER_ID)) {
            Path config = writeConfig(tempDir.resolve("alpha.properties"), defaultConfig("state", server.baseUrl()));

            try (AlphaProcessHarness first = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertEquals("ready", first.readStdoutJson(TIMEOUT).path("type").asText());
                first.closeStdin();
                assertEquals(0, first.waitForExit(TIMEOUT));
            }

            server.setStreamId(UUID.randomUUID().toString());
            try (AlphaProcessHarness second = AlphaProcessHarness.start(config, tempDir, defaultEnv())) {
                assertNotEquals(0, second.waitForExit(TIMEOUT));
                assertTrue(second.stdoutLines().isEmpty(), "身份不一致时不应输出 ready");
                assertTrue(server.ingestRequests().isEmpty());

                JsonNode fatal = second.lastStderrFatalJson();
                assertEquals("fatal", fatal.path("type").asText());
                assertEquals("MEMORY_IDENTITY_MISMATCH", fatal.path("code").asText());
                assertFalse(fatal.path("field").asText().isBlank());
            }
        }
    }
}
