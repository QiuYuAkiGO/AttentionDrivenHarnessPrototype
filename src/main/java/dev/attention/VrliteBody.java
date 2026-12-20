package dev.attention;

import static dev.attention.Json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** 单次短动作。先本地完整生成和验证，再按显式请求使用独立 Actor。 */
final class VrliteBody {
  static final String MODEL = "ARDY-SOMA-RP-30FPS-Horizon60";
  private static final Set<String> OPTIONS = Set.of("body", "body-plan", "provider", "model",
      "config", "out", "python", "body-actor", "identity-dir");

  static void run(Map<String, String> opts) throws Exception {
    boolean replay = opts.containsKey("body-plan");
    boolean online = opts.containsKey("body-actor");
    String provider = opts.getOrDefault("provider", "ollama");
    if (!OPTIONS.containsAll(opts.keySet()) || opts.values().stream().anyMatch(String::isBlank)
        || replay == opts.containsKey("body") || online != opts.containsKey("identity-dir")
        || replay && !Collections.disjoint(opts.keySet(), Set.of("provider", "model", "config"))
        || !Set.of("ollama", "cloud").contains(provider)
        || opts.containsKey(provider.equals("cloud") ? "model" : "config"))
      throw new IllegalArgumentException("身体控制参数无效，请查看 --help");

    var out = Path.of(opts.getOrDefault("out", "runs/body-" + UUID.randomUUID())).toAbsolutePath();
    if (Files.exists(out)) throw new FileAlreadyExistsException(out.toString());
    var script = Path.of("tools/ardy/motion.py").toAbsolutePath();
    if (!Files.isRegularFile(script)) throw new IOException("请在 Harness 根目录启动");
    String python = opts.getOrDefault("python", defaultPython());
    JsonNode plan;
    String planner;
    if (replay) {
      var file = Path.of(opts.get("body-plan"));
      if (Files.size(file) > 65536) throw new IOException("动作计划过大");
      plan = AlphaMcpSession.parse(Files.readString(file));
      String error = BodyPlan.violation(plan);
      if (error != null) throw new IllegalArgumentException(error);
      planner = "file";
    } else {
      var endpoint = provider.equals("cloud")
          ? Config.load("cloud", opts.containsKey("config") ? Path.of(opts.get("config")) : null,
              "serial").executor()
          : new Config.Endpoint(URI.create("http://127.0.0.1:11434/v1/chat/completions"),
              opts.getOrDefault("model", "qwen3:4b-instruct"), "ollama");
      plan = BodyPlan.fromModel(endpoint, opts.get("body"));
      planner = endpoint.model();
    }

    Files.createDirectories(out.getParent());
    Files.createDirectory(out);
    write(out.resolve("plan.json"), plan);
    System.err.println("ardy_motion → " + out);
    var builder = new ProcessBuilder(python, "-B", script.toString())
        .redirectError(out.resolve("ardy.log").toFile());
    var clip = invoke(builder, plan, 180, 2_000_000);
    var frames = validateClip(clip, plan);
    Files.writeString(out.resolve("motion.json"), str(clip));
    try (var resource = VrliteBody.class.getResourceAsStream("/vrlite/preview.html")) {
      var template = new String(Objects.requireNonNull(resource).readAllBytes(), UTF_8);
      var data = str(obj("clip", clip, "plan", plan, "planner", planner)).replace("<", "\\u003c");
      Files.writeString(out.resolve("preview.html"), template.replace("__MOTION_DATA__", data));
    }

    var report = obj("planner", planner, "model", MODEL, "frames", frames.size(), "fps", 30,
        "preview", out.resolve("preview.html").toString(), "joined", false);
    if (online) {
      var actor = new ProcessBuilder(Path.of(opts.get("body-actor")).toAbsolutePath().toString(),
          "--identity-dir", Path.of(opts.get("identity-dir")).toAbsolutePath().toString())
          .redirectError(ProcessBuilder.Redirect.DISCARD);
      var result = invoke(actor, obj("invite", Vrlite.readInvite(), "frames", frames), 35, 4096);
      report.set("actor", receipt(result, frames.size()));
      report.put("joined", true);
    }
    write(out.resolve("report.json"), report);
    System.out.println(str(report));
  }

  private static String defaultPython() {
    for (String file : List.of(".vrlite/venv/Scripts/python.exe", ".vrlite/venv/bin/python"))
      if (Files.isRegularFile(Path.of(file))) return Path.of(file).toAbsolutePath().toString();
    return "python";
  }

  // 管道写入、输出读取和子进程退出共用期限。只接收一份有限大小的完整 JSON。
  private static JsonNode invoke(ProcessBuilder builder, JsonNode input, int seconds, int limit)
      throws Exception {
    var process = builder.start();
    var io = new FutureTask<>(() -> {
      try (var writer = process.outputWriter(UTF_8)) { writer.write(str(input)); }
      byte[] bytes = process.getInputStream().readNBytes(limit + 1);
      if (bytes.length > limit || process.waitFor() != 0) throw new IOException();
      return AlphaMcpSession.parse(new String(bytes, UTF_8));
    });
    Thread.ofPlatform().daemon().start(io);
    try {
      return io.get(seconds, TimeUnit.SECONDS);
    } catch (TimeoutException | ExecutionException e) {
      throw new IOException(builder.redirectError().file() == null
          ? "身体 Actor 未确认，请核对房间状态，勿自动重发"
          : "ARDY 推理未完成，请检查输出目录的 ardy.log");
    } finally {
      Vrlite.stop(process);
    }
  }

  /** 仅向 Actor 传入相对根轨迹和三个跟踪器，完整骨架保留在本地。 */
  static List<ObjectNode> validateClip(JsonNode clip, JsonNode plan) throws IOException {
    var frames = clip.path("frames");
    if (!MODEL.equals(clip.path("model").textValue()) || !clip.path("fps").isInt()
        || clip.path("fps").intValue() != 30
        || !frames.isArray() || frames.size() != BodyPlan.frameCount(plan)
        || !clip.path("joints").isArray() || clip.path("joints").size() != 30
        || !clip.path("parents").isArray() || clip.path("parents").size() != 30)
      throw new IOException("动作模型、骨架或帧数错误");
    var result = new ArrayList<ObjectNode>();
    for (var frame : frames) {
      var root = frame.path("root_mm");
      var yaw = frame.path("yaw_rad");
      var trackers = frame.path("trackers_mm");
      var rotations = frame.path("rotations_xyzw");
      var bones = frame.path("joints_mm");
      vector(root, 3, 3000);
      // The helper may solve the joints but cannot add locomotion to the approved plan.
      double t = result.size() / (frames.size() - 1.0);
      double ease = t * t * (3 - 2 * t);
      if (root.get(1).doubleValue() != 0
          || Math.abs(root.get(0).doubleValue() - ease * plan.get("right_mm").intValue()) > .501
          || Math.abs(root.get(2).doubleValue() + ease * plan.get("forward_mm").intValue()) > .501
          || !yaw.isNumber() || !Double.isFinite(yaw.doubleValue())
          || Math.abs(yaw.doubleValue() + ease * Math.toRadians(plan.get("turn_deg").intValue())) > .000001
          || !trackers.isArray() || trackers.size() != 3 || !rotations.isArray() || rotations.size() != 3
          || !bones.isArray() || bones.size() != 30)
        throw new IOException("无效身体帧");
      for (var bone : bones) vector(bone, 3, 5000);
      for (var pos : trackers) vector(pos, 3, 2600);
      for (var q : rotations) {
        vector(q, 4, 1);
        double norm = 0;
        for (var v : q) norm += v.doubleValue() * v.doubleValue();
        if (Math.abs(norm - 1) > .001) throw new IOException("非单位四元数");
      }
      result.add(obj("root_mm", root, "yaw_rad", yaw, "trackers_mm", trackers, "rotations_xyzw", rotations));
    }
    return result;
  }

  private static void vector(JsonNode values, int size, int limit) throws IOException {
    if (!values.isArray() || values.size() != size) throw new IOException("身体向量维数错误");
    for (var v : values)
      if (!v.isNumber() || !(Math.abs(v.doubleValue()) <= limit))
        throw new IOException("身体向量越界");
  }

  static JsonNode receipt(JsonNode result, int count) throws IOException {
    int sent = result.path("sent").asInt();
    int matched = result.path("matched").asInt();
    String transport = result.path("transport").asText();
    var corrections = result.path("root_corrections");
    if (!Set.of("quic", "wss").contains(transport) || !result.path("left").booleanValue()
        || !result.path("sent").isInt() || !result.path("matched").isInt()
        || !corrections.isInt() || corrections.intValue() < 0 || corrections.intValue() > matched
        || !result.path("final_echo").booleanValue() || sent * 2L < count || sent > count
        || matched * 2L < sent || matched > sent)
      throw new IOException("身体 Actor 回执不足，动作结果未知");
    return obj("sent", sent, "matched", matched, "transport", transport, "left", true,
        "root_corrections", corrections.intValue(), "final_echo", true);
  }
}
