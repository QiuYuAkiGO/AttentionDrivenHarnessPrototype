package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** 评分和执行共用的模型入口，供前台调度独占调用资格。 */
final class AlphaModel implements AutoCloseable {
  private final Config.Endpoint endpoint;
  private final ExecutorService calls = Executors.newVirtualThreadPerTaskExecutor();
  private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

  /** 在启动边界解析主线串行模型配置。 */
  AlphaModel(AlphaConfig config) {
    try {
      endpoint = config.provider().equals("cloud")
          ? Config.load("cloud", config.modelConfig(), "serial").executor() : null;
    } catch (Exception e) {
      throw new AlphaSession.Fatal("INVALID_CONFIG", "modelConfig");
    }
  }

  /** 发起一次可取消的结构化模型调用，固定相同现场的共享消息前缀。 */
  Future<JsonNode> submit(String operation, ObjectNode context, ObjectNode input) {
    return calls.submit(() -> endpoint == null ? mock(operation, input) : cloud(operation, context, input));
  }

  /** 使用 OpenAI 兼容接口调用主线 EXEC 模型。 */
  private JsonNode cloud(String operation, ObjectNode context, ObjectNode input)
      throws IOException, InterruptedException {
    boolean score = operation.equals("score_batch");
    var messages = List.of(
        Json.obj("role", "system", "content", Requests.MAIN_PERSONA),
        Json.obj("role", "user", "content", Json.str(context)),
        Json.obj("role", "user", "content", Json.str(Json.obj("operation", operation, "instructions",
            score ? Requests.BATCH_PROMPT + """
                candidates 每项包含 eventId 和已核验的 text。使用字段 eventId、baseImportance、
                baseUrgency、importanceRatePerMin、urgencyRatePerMin、validMinutes 返回每项评分。
                """ : Requests.EXEC_PROMPT + """
                若回复包含外部事实，则列出所用 evidence.ref 到 source_refs；只用合格证据。
                """, "input", input))));
    var body = Json.obj("model", endpoint.model(), "messages", messages, "stream", false,
        "response_format", Json.obj("type", "json_object"));
    var request = HttpRequest.newBuilder(endpoint.uri()).timeout(Duration.ofSeconds(30))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + endpoint.secret())
        .POST(HttpRequest.BodyPublishers.ofString(Json.str(body))).build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) throw new IOException("模型调用 HTTP " + response.statusCode());
    var content = Json.parse(response.body()).path("choices").path(0).path("message").path("content");
    if (!content.isTextual()) throw new IOException("模型未返回结构化结果");
    return Json.parse(content.textValue());
  }

  /** 离线驱动按类型和已核验证据生成确定性结果，走与云模型相同的提交入口。 */
  private static JsonNode mock(String operation, ObjectNode input) {
    if (operation.equals("score_batch")) {
      var result = Json.obj();
      var scores = result.putArray("scores");
      for (var candidate : input.path("candidates")) {
        int priority = switch (candidate.path("type").asText()) {
          case "background" -> 20;
          case "reminder", "checklist", "task" -> 65;
          default -> 50;
        };
        scores.add(Json.obj("eventId", candidate.path("eventId"), "baseImportance", priority,
            "baseUrgency", priority, "importanceRatePerMin", 0, "urgencyRatePerMin", 0,
            "validMinutes", 10));
      }
      return result;
    }
    var target = input.path("target");
    int count = target.path("committedCount").asInt();
    if (target.path("items").isArray())
      return Json.obj("eventId", target.path("eventId"), "kind", "append", "index", count,
          "value", target.path("items").get(count), "checkpoint", Json.obj("nextIndex", count + 1));
    var references = Json.M.createArrayNode();
    var text = new java.util.StringJoiner("\n");
    for (var item : input.path("evidence")) {
      text.add(item.path("text").asText());
      references.add(item.path("ref"));
    }
    return Json.obj("eventId", target.path("eventId"), "kind", "notify", "index", 0,
        "value", text.length() == 0 ? "现有证据不足，无法确认。" : text.toString(),
        "source_refs", references, "checkpoint", Json.obj("nextIndex", 1));
  }

  /** 取消在途模型调用并释放 HTTP 资源。 */
  @Override public void close() {
    calls.shutdownNow();
    http.shutdownNow();
  }
}
