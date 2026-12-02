package dev.attention;

import static dev.attention.Domain.Mode;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;

final class StressReport {
  static void write(Path dir, Config cfg, String group, List<Scenes.Case> cases)
      throws IOException {
    var runs = new ArrayList<ObjectNode>();
    var counters = new LinkedHashMap<String, Long>();
    var details = new StringBuilder();
    int passed = 0, peakInFlight = 0;
    for (var question : cases) {
      details.append("\n## ").append(question.title()).append("\n\n");
      for (var mode : cfg.modes()) {
        for (int round = 1; round <= 3; round++) {
          Path resultFile =
              Path.of(group, mode.name(), question.id(), "round-" + round, "result.json");
          var result = M.readTree(dir.resolve(resultFile).toFile());
          boolean ok = result.required("passed").asBoolean();
          if (ok) passed++;
          String path = resultFile.toString().replace('\\', '/');
          var variants = result.required("variants");
          runs.add(
              obj(
                  "case",
                  question.id(),
                  "mode",
                  mode,
                  "round",
                  round,
                  "passed",
                  ok,
                  "result",
                  path,
                  "errors",
                  variants.findValues("errors"),
                  "measurements",
                  variants.findValues("measurements")));
          var readings = new ArrayList<String>();
          for (var v : variants) {
            for (String k : Evaluation.COUNTERS)
              counters.merge(k, v.required(k).asLong(), Long::sum);
            if (cfg.serial()) {
              peakInFlight = Math.max(peakInFlight, v.path("peakInFlight").asInt());
              counters.merge("criticalSwitches", v.path("criticalSwitches").asLong(), Long::sum);
              counters.merge("cooldownViolations", v.path("cooldownViolations").asLong(), Long::sum);
            }
            for (var measurement : v.required("measurements")) {
              var check = measurement.required("check");
              var observed = measurement.required("observed");
              readings.add(
                  switch (check.required("op").asText()) {
                    case "importanceRise" ->
                        check.required("id").asText()
                            + " 重要度 "
                            + observed.get("before")
                            + " → "
                            + observed.get("after");
                    case "contenders" -> "同时可执行 " + observed.get("actual") + " 项";
                    case "nudges" ->
                        check.get("id").asText() + " 收到 " + observed.get("actual") + " 次独立催办";
                    case "maxPreemptions" ->
                        "抢占 " + observed.get("actual") + " 次，上限 " + check.get("max") + " 次";
                    default -> throw new IllegalArgumentException("未知压力测试指标");
                  });
            }
            for (var error : v.required("errors")) readings.add(error.asText());
          }
          details
              .append("- ")
              .append(mode == Mode.BOUNDARY ? "步骤边界" : "生成中途")
              .append(" · 第 ")
              .append(round)
              .append(" 轮 · [")
              .append(ok ? "通过" : "未通过")
              .append("](")
              .append(path)
              .append(")　")
              .append(String.join("，", readings))
              .append('\n');
        }
      }
    }
    Json.write(
        dir.resolve("summary.json"),
        obj(
            "suite",
            group,
            "profile",
            cfg.profile(),
            "holdMs",
            cfg.holdMs(),
            "provider",
            cfg.provider(),
            "model",
            cfg.executor().model(),
            "peakInFlight",
            peakInFlight,
            "planned",
            cases.size() * cfg.modes().size() * 3,
            "run",
            runs.size(),
            "passed",
            passed,
            "counters",
            counters,
            "trials",
            runs));
    Files.writeString(
        dir.resolve("report.md"),
        (group.equals("life") ? "# 日常生活与极端场景" : group.equals("escalation") ? "# 重复催促与严重事件" : "# 补充压力测试")
            + "\n\n"
            + (cfg.serial() ? "单主模型串行，抢占冷却 30 秒。模型 " + cfg.executor().model() + "。"
                : cfg.profile().equals("production")
                ? "生产窗口 " + cfg.holdMs() / 60000 + " 分钟。"
                : "演示窗口 500 毫秒。")
            + (cfg.provider().equals("cloud") ? "云模型" : "本地模拟")
            + "共通过 "
            + passed
            + " / "
            + runs.size()
            + " 场。每种启用的模式各跑三轮。\n\n抢占后恢复并完成 "
            + counters.get("successfulResumptions")
            + " / "
            + counters.get("preemptions")
            + " 次，重复动作 "
            + counters.get("duplicates")
            + " 次，失焦提交 "
            + counters.get("staleCommits")
            + " 次，串任务写入 "
            + counters.get("crossTask")
            + " 次。\n"
            + (cfg.serial() ? "\n每场在途推理请求峰值 " + peakInFlight + "，加急抢占 "
                + counters.get("criticalSwitches") + " 次，冷却期普通抢占 "
                + counters.get("cooldownViolations") + " 次。\n" : "")
            + details);
  }

  private StressReport() {}
}
