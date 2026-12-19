package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 阶段一黑盒测试共享配置、信封构造与只读状态轮询辅助方法。
 */
final class AlphaTestSupport {

    static final String TOKEN_ENV = "ALPHA_TEST_MEMORY_TOKEN";
    static final String TOKEN_VALUE = "secret-alpha-stage1-token-do-not-leak";
    static final String CHARACTER_ID = "alpha-char-1";
    static final String SOURCE_INSTANCE = "alpha-src-1";
    static final String ACCOUNT_ID = "765681548";
    static final String ALLOWED_GROUP_ID = "242088838";
    static final String ALLOWED_PRIVATE_PEER_ID = "2285027817";
    static final Duration TIMEOUT = Duration.ofSeconds(10);

    private AlphaTestSupport() {}

    static Map<String, String> defaultConfig(String dataDir, String memoryBaseUrl) {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("interactionProtocol", AlphaMcpTestSupport.PROTOCOL);
        props.put("dataDirectory", dataDir);
        props.put("memoryBaseUrl", memoryBaseUrl);
        props.put("characterId", CHARACTER_ID);
        props.put("sourceInstance", SOURCE_INSTANCE);
        props.put("accessTokenEnv", TOKEN_ENV);
        props.put("accountId", ACCOUNT_ID);
        props.put("allowedGroupIds", ALLOWED_GROUP_ID);
        props.put("allowedPrivatePeerIds", ALLOWED_PRIVATE_PEER_ID);
        return props;
    }

    static Path writeConfig(Path configPath, Map<String, String> props) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : props.entrySet()) {
            sb.append(entry.getKey()).append('=').append(entry.getValue().replace("\\", "\\\\")).append('\n');
        }
        Files.writeString(configPath, sb.toString(), StandardCharsets.UTF_8);
        return configPath;
    }

    static Map<String, String> defaultEnv() {
        return Map.of(TOKEN_ENV, TOKEN_VALUE);
    }

    static String groupConversationId(String groupId) {
        return "group:onebot:" + ACCOUNT_ID + ":" + groupId;
    }

    static String privateConversationId(String peerId) {
        return "c2c:onebot:" + ACCOUNT_ID + ":" + peerId;
    }

    static ObjectNode receiveNode(
            String chatType,
            String chatId,
            String senderId,
            String messageId,
            String occurredAt,
            String receivedAt,
            String content,
            String replyToMessageId) {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "receive");
        node.put("account_id", ACCOUNT_ID);
        node.put("chat_type", chatType);
        node.put("chat_id", chatId);
        node.put("sender_id", senderId);
        node.put("message_id", messageId);
        node.put("occurred_at", occurredAt);
        node.put("received_at", receivedAt);
        node.put("content", content);
        if (replyToMessageId != null) {
            node.put("reply_to_message_id", replyToMessageId);
        }
        return node;
    }

    static String statusJson(String eventId) throws IOException {
        ObjectNode node = AlphaProcessHarness.MAPPER.createObjectNode();
        node.put("op", "status");
        node.put("event_id", eventId);
        return AlphaProcessHarness.MAPPER.writeValueAsString(node);
    }

    static JsonNode pollStatus(
            AlphaProcessHarness harness,
            String eventId,
            Predicate<JsonNode> condition,
            Duration maxWait) throws Exception {
        long deadline = System.nanoTime() + maxWait.toNanos();
        JsonNode last = null;
        while (System.nanoTime() < deadline) {
            last = harness.sendAndReadJson(statusJson(eventId), TIMEOUT);
            if (condition.test(last)) {
                return last;
            }
            Thread.sleep(150);
        }
        return last;
    }
}
