package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** 前台和后台共用的单工具调用入口。 */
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

  /** 把一次完整的问答规划及作答交给现有单槽的可取消工作。 */
  <T> Future<T> submit(Callable<T> work) { return calls.submit(work); }

  /** 当前工具请求的响应。网络可重试错误与明确拒绝分开处理。 */
  record ToolReply(JsonNode body, int status) {}

  /** 使用 EXEC 端点，工具协议不叠加旧 JSON 模式。 */
  ToolReply toolRequest(ObjectNode body, long millis) throws InterruptedException {
    if (endpoint == null) return offlineTool(body);
    var request = HttpRequest.newBuilder(endpoint.uri()).timeout(Duration.ofMillis(millis))
        .header("Content-Type", "application/json")
        .header("Authorization", "Bearer " + endpoint.secret())
        .POST(HttpRequest.BodyPublishers.ofString(Json.str(body.put("model",endpoint.model())))).build();
    HttpResponse<String> response;
    try { response = http.send(request, HttpResponse.BodyHandlers.ofString()); }
    catch (IOException failure) { return new ToolReply(null,503); }
    if (response.statusCode()!=200) return new ToolReply(null,response.statusCode());
    try { return new ToolReply(AlphaMcpSession.parse(response.body()),200); }
    catch (IOException malformed) { return new ToolReply(Json.obj(),200); }
  }

  /** 离线模型只根据本次可见工具和冻结输入选择单个调用，复用正式校验和提交。 */
  private static ToolReply offlineTool(ObjectNode body) {
    var input = Json.parse(body.path("messages").path(1).path("content").asText());
    var names = new java.util.HashSet<String>();
    body.path("tools").forEach(t -> names.add(t.path("function").path("name").asText()));
    String name;
    ObjectNode args;
    if (names.contains("append_current")) {
      name = "append_current";
      args = Json.obj("index", input.path("checklist").path("current_index"));
    } else if (names.contains("reply_current")) {
      name = "reply_current";
      String text = input.path("event").path("text").asText();
      args = Json.obj("text", text.isBlank() ? "收到。" : text);
    } else if (names.contains("submit_analysis")) {
      name = "submit_analysis";
      String text = input.path("target").path("text").asText().stripTrailing();
      boolean question = text.endsWith("?") || text.endsWith("？");
      args = Json.obj("kind", question ? "QUESTION" : "FACT", "fact_spans", List.of());
    } else if (names.contains("submit_notes")) {
      name = "submit_notes";
      args = Json.obj("notes", List.of());
    } else {
      name = "submit_pages";
      args = Json.obj();
      var pages = args.putArray("pages");
      for (var source : input.path("batch_sources")) {
        var fact = Json.obj("text", source.path("text").asText().replace('\n',' ').replace('\r',' '),
            "refs", List.of(source.path("ref")));
        pages.add(Json.obj("name","source-" + pages.size(),"title","原文记录","description","离线原文",
            "facts",List.of(fact),"links",List.of()));
      }
    }
    var call = Json.obj("id","offline-" + body.path("messages").size(),"type","function",
        "function",Json.obj("name",name,"arguments",Json.str(args)));
    var message = Json.obj("role","assistant","content",null,"tool_calls",List.of(call));
    return new ToolReply(Json.obj("choices",List.of(Json.obj("finish_reason","tool_calls","message",message))),200);
  }

  /** 取消在途模型调用并释放 HTTP 资源。 */
  @Override public void close() {
    calls.shutdownNow();
    http.shutdownNow();
  }
}
