package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/** 校验并冻结入站事件的注意力属性，供前台调度与重启恢复使用。 */
final class AlphaAttention {
  private static final Set<String> FIELDS = Set.of("type", "isCritical", "times", "source_refs",
      "relatedIds", "items");
  private static final Set<String> TYPES = Set.of("message", "task", "background", "reminder",
      "checklist", "nudge");
  private static final Set<String> TIMES = Set.of("notBefore", "deadline", "expires", "blocksAt");
  static final Pattern MESSAGE_ID = Pattern.compile("msg:[0-9a-f]{64}");

  /** 读取可选属性，核对引用格式与已知关联的会话归属。 */
  static ObjectNode parse(JsonNode frame, AlphaEvent event, AlphaLedger ledger) throws SQLException {
    if (!frame.has("attention")) return Json.obj();
    JsonNode raw = frame.path("attention");
    if (!raw.isObject()) throw new AlphaEvent.InvalidInput("attention");
    AlphaEvent.validateFields(raw, FIELDS);
    ObjectNode value = Json.obj();
    String type = raw.has("type") ? AlphaControl.choice(raw, "type", TYPES) : "message";
    if (!type.equals("message")) value.put("type", type);
    if (raw.has("isCritical") && !raw.path("isCritical").isBoolean())
      throw new AlphaEvent.InvalidInput("isCritical");
    if (raw.path("isCritical").asBoolean()) value.put("isCritical", true);
    if (raw.has("times")) {
      JsonNode times = raw.path("times");
      if (!times.isObject()) throw new AlphaEvent.InvalidInput("times");
      AlphaEvent.validateFields(times, TIMES);
      ObjectNode normalized = Json.obj();
      for (String field : TIMES) if (times.has(field))
        normalized.put(field, AlphaEvent.instant(times, field).toString());
      if (!normalized.isEmpty()) value.set("times", normalized);
    }
    if (raw.has("source_refs")) {
      JsonNode refs = array(raw, "source_refs", 128);
      var distinct = new HashSet<JsonNode>();
      for (JsonNode ref : refs) if (!distinct.add(AlphaControl.reference(ref, "source_refs")))
        throw new AlphaEvent.InvalidInput("source_refs");
      if (!refs.isEmpty()) value.set("source_refs", refs);
    }
    if (raw.has("relatedIds")) {
      JsonNode ids = array(raw, "relatedIds", 128);
      var distinct = new HashSet<String>();
      for (JsonNode id : ids) {
        if (!id.isTextual() || !MESSAGE_ID.matcher(id.textValue()).matches()
            || !distinct.add(id.textValue()) || id.textValue().equals(event.key(event.messageId())))
          throw new AlphaEvent.InvalidInput("relatedIds");
        var entry = ledger.find(id.textValue());
        if (!sameConversation(event, entry)) throw new AlphaEvent.InvalidInput("relatedIds");
      }
      if (!ids.isEmpty()) value.set("relatedIds", ids);
    }
    if (type.equals("nudge") && value.path("relatedIds").isEmpty()) {
      var reply = event.replyId() == null ? null : ledger.find(event.key(event.replyId()));
      if (!sameConversation(event, reply) || reply.key().equals(event.key(event.messageId())))
        throw new AlphaEvent.InvalidInput("relatedIds");
    }
    if (type.equals("checklist") || raw.has("items")) {
      JsonNode items = array(raw, "items", Integer.MAX_VALUE);
      if (!type.equals("checklist") || items.isEmpty()) throw new AlphaEvent.InvalidInput("items");
      for (JsonNode item : items) {
        if (!item.isTextual() || !AlphaConfig.validText(item.textValue(), Integer.MAX_VALUE)) throw new AlphaEvent.InvalidInput("items");
      }
      value.set("items", items);
    }
    return value;
  }

  /** 校验数组形状和长度。 */
  private static JsonNode array(JsonNode object, String field, int limit) {
    JsonNode value = object.path(field);
    if (!value.isArray() || value.size() > limit) throw new AlphaEvent.InvalidInput(field);
    return value;
  }

  /** 关联仅指向同一会话的已有记录。 */
  private static boolean sameConversation(AlphaEvent event, AlphaLedger.Entry entry) {
    return entry != null && event.chatType().equals(entry.chatType()) && event.chatId().equals(entry.chatId());
  }

  /** 将模型提取的时间以首收时间为基准解析，入口给出的时刻优先。 */
  static ObjectNode modelTimes(JsonNode score, Instant received, JsonNode attention) {
    var result = Json.obj();
    var times = score.path("times");
    if (!times.isMissingNode() && !times.isNull() && !times.isObject())
      throw new IllegalArgumentException("times");
    for (String field : TIMES) {
      if (attention.path("times").has(field) || !times.hasNonNull(field)) continue;
      result.put(field, instant(times, field).toString());
    }
    var relative = score.path("relative");
    if (!relative.isMissingNode() && !relative.isNull()) {
      if (!relative.isObject() || (relative.has("notifyAtDue") && !relative.path("notifyAtDue").isBoolean()))
        throw new IllegalArgumentException("relative");
      try {
        Instant due = received.plus(Requests.relativeDuration(relative, "after"));
        if (!attention.path("times").has("deadline")) result.put("deadline", due.toString());
        if (!attention.path("times").has("notBefore")) {
          if (relative.hasNonNull("lead"))
            result.put("notBefore", due.minus(Requests.relativeDuration(relative, "lead")).toString());
          else if (relative.path("notifyAtDue").asBoolean()) result.put("notBefore", due.toString());
        }
      } catch (java.time.DateTimeException | ArithmeticException e) {
        throw new IllegalArgumentException("relative", e);
      }
    }
    return result;
  }

  /** 在模型结果边界将错误时刻作为非法评分处理。 */
  private static Instant instant(JsonNode times, String field) {
    try {
      return AlphaEvent.instant(times, field);
    } catch (AlphaEvent.InvalidInput e) {
      throw new IllegalArgumentException(field, e);
    }
  }

  /** 读取已冻结的时间边界，缺省时返回空值。 */
  static Instant time(JsonNode attention, String field) {
    JsonNode value = attention.path("times").path(field);
    return value.isTextual() ? Instant.parse(value.textValue()) : null;
  }
}
