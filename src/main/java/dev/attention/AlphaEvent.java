package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.regex.Pattern;

record AlphaEvent(
    String account, String chatType, String chatId, String sender, String messageId,
    Instant occurred, Instant received, String content, String replyId) {
  private static final Pattern TIME = Pattern.compile(
      "[0-9]{4}-[0-9]{2}-[0-9]{2}[Tt][0-9]{2}:[0-9]{2}:[0-9]{2}"
          + "(?:\\.[0-9]{1,9})?(?:[Zz]|[+-][0-9]{2}:[0-9]{2})");
  private static final Set<String> FIELDS = Set.of("op", "account_id", "chat_type", "chat_id",
      "sender_id", "message_id", "occurred_at", "received_at", "content", "reply_to_message_id");

  // 白名单先于正文校验，范围外的消息不进入账本或 Memory。
  static AlphaEvent admit(JsonNode frame, AlphaConfig config) {
    String account = matching(frame, "account_id", AlphaConfig.ACCOUNT);
    if (!account.equals(config.account())) return null;
    String chatType = text(frame, "chat_type");
    if (!chatType.equals("group") && !chatType.equals("private")) throw invalid("chat_type");
    String chatId = matching(frame, "chat_id",
        chatType.equals("group") ? AlphaConfig.GROUP : AlphaConfig.ACCOUNT);
    if (!config.allows(chatType, chatId)) return null;
    String sender = matching(frame, "sender_id", AlphaConfig.ACCOUNT);
    if (sender.equals(account)) return null;
    if (chatType.equals("private") && !chatId.equals(sender)) throw invalid("sender_id");
    validateFields(frame, FIELDS);
    return new AlphaEvent(account, chatType, chatId, sender, bounded(frame, "message_id", 128),
        instant(frame, "occurred_at"), instant(frame, "received_at"), bounded(frame, "content", 32768),
        frame.has("reply_to_message_id") ? bounded(frame, "reply_to_message_id", 128) : null);
  }

  String conversation() {
    return (chatType.equals("group") ? "group" : "c2c") + ":onebot:" + account + ":" + chatId;
  }

  String key(String channelMessageId) {
    return "msg:" + Json.hash((conversation() + "\n" + channelMessageId).getBytes(StandardCharsets.UTF_8));
  }

  ObjectNode ingest(AlphaConfig config, JsonNode reply) {
    String conversation = conversation();
    ObjectNode context = Json.obj("character_id", config.character(), "conversation_id", conversation,
        "session_id", conversation, "actor_id", sender, "role", "ROUTER");
    boolean privateChat = chatType.equals("private");
    if (privateChat) context.set("qq", Json.obj("account_id", account, "peer_id", chatId));
    ObjectNode channel = Json.obj("platform", "qq", "type", privateChat ? "qq_private" : "qq_group",
        "account_id", account, "sender_id", sender, "message_id", messageId,
        "conversation_id", conversation);
    var command = Json.obj("context", context, "source_instance", config.source(),
        "event_id", key(messageId), "kind", "observation", "occurred_at", occurred.toString(),
        "content", content, "speaker", sender, "source_venue", conversation, "privacy", "private",
        "channel", channel);
    if (reply != null) command.set("reply_to", reply);
    return command;
  }

  static String matching(JsonNode frame, String field, Pattern pattern) {
    String value = text(frame, field);
    if (!pattern.matcher(value).matches()) throw invalid(field);
    return value;
  }

  static String text(JsonNode frame, String field) {
    JsonNode value = frame.path(field);
    if (!value.isTextual()) throw invalid(field);
    return value.textValue();
  }

  static void validateFields(JsonNode frame, Set<String> allowed) {
    var fields = frame.fieldNames();
    while (fields.hasNext()) {
      String field = fields.next();
      if (!allowed.contains(field)) throw invalid(field);
    }
  }

  private static String bounded(JsonNode frame, String field, int max) {
    String value = text(frame, field);
    if (!AlphaConfig.validText(value, max)) throw invalid(field);
    return value;
  }

  private static Instant instant(JsonNode frame, String field) {
    try {
      return OffsetDateTime.parse(matching(frame, field, TIME)).toInstant();
    } catch (DateTimeParseException e) {
      throw invalid(field);
    }
  }

  private static InvalidInput invalid(String field) {
    return new InvalidInput(field);
  }

  static final class InvalidInput extends RuntimeException {
    InvalidInput(String field) { super(field); }
  }
}
