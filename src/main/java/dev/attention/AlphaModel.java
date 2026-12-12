package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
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

  private static final String SCORE_PROMPT = """
      为 input.candidates 的每项返回恰好一条评分，eventId 使用候选原值。
      baseImportance 衡量对用户目标的价值，baseUrgency 衡量延迟造成的损失，两者均为 0–100 的整数。
      importanceRatePerMin 和 urgencyRatePerMin 表达每个业务分钟的分值变化，必须为有限数字。
      validMinutes 为正整数。判断当前焦点继续下一步的价值时使用相同标尺。
      以候选的 receivedAt 为基准提取明确时间。times 可提供带时区的 notBefore、deadline、
      expires、blocksAt，未知时省略或填 null。相对时间通过 relative 提供，示例：
      {"after":{"value":10,"unit":"minute"},"lead":null,"notifyAtDue":false}。
      after 是事项距首收的时长，lead 是提前提醒的时长，单位用 second、minute、hour 或 day。
      明确要求到点提醒时设置 notifyAtDue。输入已有的结构化时间优先。isCritical 由入口决定。
      若原文催办明确关联的旧任务，nudgeTargets 可列出对应的关联 ID，纯催办可设置 contextOnly=true。
      只返回完整 JSON 对象，例如：
      {"scores":[{"eventId":"msg:0000000000000000000000000000000000000000000000000000000000000001",
      "baseImportance":60,"baseUrgency":40,"importanceRatePerMin":0,"urgencyRatePerMin":0.5,
      "validMinutes":10}]}
      """;

  /** 构造包含共享现场和用途后缀的首轮对话。 */
  List<ObjectNode> messages(String operation, ObjectNode context, ObjectNode input) {
    return List.of(
        Json.obj("role", "system", "content", Requests.MAIN_PERSONA),
        Json.obj("role", "user", "content", Json.str(context)),
        Json.obj("role", "user", "content", Json.str(Json.obj("operation", operation, "instructions",
            operation.equals("score_batch") ? SCORE_PROMPT : Requests.EXEC_PROMPT + """
                若回复包含外部事实，则列出所用 evidence.ref 到 source_refs；只用合格证据。
                """, "input", input))));
  }

  /** 发起可取消的执行调用，执行仍按原方式解析回复。 */
  Future<String> submit(String operation, ObjectNode context, ObjectNode input) {
    return submit(operation, input, messages(operation, context, input), List.of());
  }

  /** 按冻结首轮和已有修复对话发起一次可取消的调用，保留模型原始正文。 */
  Future<String> submit(String operation, ObjectNode input, List<ObjectNode> base, List<JsonNode> repairs) {
    var messages = new ArrayList<JsonNode>(base);
    messages.addAll(repairs);
    return calls.submit(() -> endpoint == null ? Json.str(mock(operation, input)) : cloud(messages));
  }

  /** 使用 OpenAI 兼容接口取得模型原文，缺失的 content 交由评分契约校验。 */
  private String cloud(List<JsonNode> messages) throws IOException, InterruptedException {
    var body = Json.obj("model", endpoint.model(), "messages", messages, "stream", false,
        "response_format", Json.obj("type", "json_object"));
    var request = HttpRequest.newBuilder(endpoint.uri()).timeout(Duration.ofSeconds(30))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + endpoint.secret())
        .POST(HttpRequest.BodyPublishers.ofString(Json.str(body))).build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) throw new IOException("模型调用 HTTP " + response.statusCode());
    return Json.parse(response.body()).path("choices").path(0).path("message").path("content").textValue();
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
