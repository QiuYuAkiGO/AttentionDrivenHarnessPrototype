package dev.attention;

import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;

/** 只收集一次动作意图。模型修正参数期间不加载身体模型，也不进房。 */
final class BodyPlan {
  private static final String TOOL = "ardy_motion";
  private static final JsonNode SCHEMA =
      parse(AlphaMcpSession.resource("tools.json")).path(TOOL).path("inputSchema");
  private ObjectNode plan;

  static ObjectNode fromModel(Config.Endpoint endpoint, String instruction) throws Exception {
    var body = new BodyPlan();
    try (var model = new AlphaModel(endpoint);
         var dialog = new AlphaToolDialog("body", Set.of(TOOL), obj("instruction", instruction), body::stage)) {
      for (int i = 0; i < 3; i++) {
        var request = dialog.request().put("temperature", 0).put("max_tokens", 2400);
        if (endpoint.deepseek()) request.set("thinking", obj("type", "disabled"));
        var reply = model.toolRequest(request, 60_000);
        if (reply.status() != 200 || reply.body() == null)
          throw new IOException("身体规划模型请求失败，HTTP " + reply.status());
        if (dialog.accept(reply.body()) == AlphaToolDialog.Result.FINISHED)
          return body.plan;
      }
    }
    throw new IOException("没有收到合规的 ardy_motion 工具调用，已停止");
  }

  private ObjectNode stage(String name, ObjectNode args) {
    String error = violation(args);
    if (error != null) return AlphaToolDialog.error("INVALID_ARGUMENT", "", error);
    plan = args.deepCopy();
    return AlphaToolDialog.success(obj("planned", true));
  }

  static int frameCount(JsonNode plan) {
    return (plan.path("duration_ms").intValue() * 30 + 500) / 1000;
  }

  // 文件回放与模型共用同一套封闭声明和跨字段检查。
  static String violation(JsonNode plan) {
    String path = AlphaToolDialog.violation(SCHEMA, plan, "");
    if (path != null) return "动作字段不符合工具声明 " + path;
    int ms = plan.get("duration_ms").intValue();
    double distance = Math.hypot(plan.get("forward_mm").intValue(), plan.get("right_mm").intValue());
    if (distance > Math.min(3000, 1.5 * ms)) return "路程超过 3 米或平均速度超过 1.5 米/秒";
    if (distance == 0 && plan.get("turn_deg").intValue() == 0
        && plan.get("targets").isEmpty() && plan.path("look").isEmpty())
      return "缺少移动、转向或关节目标";
    var last = new HashMap<String, Integer>();
    for (String track : List.of("targets", "look")) {
      for (var point : plan.path(track)) {
        int at = point.get("at_ms").intValue();
        String joint = point.path("joint").asText("look");
        if (at > ms || at < last.getOrDefault(joint, -100) + 100)
          return joint + " 的时间点须在动作时长内递增且间隔至少 100 毫秒";
        last.put(joint, at);
        if (joint.equals("look")) continue;
        int up = point.get("up_mm").intValue();
        double radius = Math.hypot(point.get("right_mm").intValue(), point.get("forward_mm").intValue());
        if (joint.equals("head") && (up < 650 || up > 1950 || radius > 650)
            || joint.endsWith("_foot") && up > 1100 || radius > 1000)
          return joint + " 目标超出身体控制范围";
      }
    }
    return null;
  }
}
