package dev.attention;

import static dev.attention.Json.*;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** 各入口互斥。桥接失败时绝不自动以新身份入房。 */
final class Vrlite {
  static void run(Map<String, String> opts) throws Exception {
    if (opts.containsKey("body") || opts.containsKey("body-plan")) {
      VrliteBody.run(opts);
      return;
    }
    boolean actor = opts.containsKey("actor");
    var allowed = actor ? Set.of("actor", "identity-dir", "chat", "grab")
                        : Set.of("bridge", "chat", "grab", "status");
    if (!allowed.containsAll(opts.keySet()) || opts.values().stream().anyMatch(String::isBlank)
        || (actor ? !opts.containsKey("identity-dir") : !opts.containsKey("bridge") || opts.size() > 2))
      throw new IllegalArgumentException("VRlite 参数无效，请查看 --help");
    if (actor) {
      String invite = readInvite();
      Process process = new ProcessBuilder(actorCommand(opts, invite))
          .redirectError(ProcessBuilder.Redirect.DISCARD).start();
      var report = new FutureTask<>(() -> actorReport(process.inputReader(UTF_8), opts.containsKey("grab")));
      Thread.startVirtualThread(report);
      try {
        if (!process.waitFor(60, TimeUnit.SECONDS)) throw new IOException("Actor 超时，结果未知");
        if (process.exitValue() != 0) throw new IOException("Actor 退出码 " + process.exitValue());
        System.out.println(str(report.get(2, TimeUnit.SECONDS)));
      } finally {
        stop(process);
      }
      return;
    }
    var bridge = new ProcessBuilder(Path.of(opts.get("bridge")).toAbsolutePath().toString())
        .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    try (var client = new VrliteClient(bridge.inputReader(UTF_8), bridge.outputWriter(UTF_8))) {
      if (opts.containsKey("status")) {
        System.out.println(str(client.status(opts.get("status"))));
      } else {
        var snapshot = client.snapshot();
        if (opts.size() == 1) {
          System.out.println(str(snapshot));
          return;
        }
        String id = UUID.randomUUID().toString();
        System.err.println("action_id=" + id);
        var result = opts.containsKey("grab") ? client.grab(id, opts.get("grab"))
                                              : client.chat(id, opts.get("chat"));
        System.out.println(str(result));
        if (!result.path("status").asText().equals("confirmed"))
          throw new IOException("动作未确认，请核对原 action_id 和快照");
      }
    } finally {
      stop(bridge);
    }
  }

  static String readInvite() throws IOException {
    String invite = System.console() == null
        ? new BufferedReader(new InputStreamReader(System.in, UTF_8)).readLine()
        : new String(Objects.requireNonNull(System.console().readPassword("VRlite 邀请码: ")));
    if (invite == null || invite.isBlank()) throw new IllegalArgumentException("缺少邀请码");
    return invite;
  }

  static void stop(Process process) throws IOException, InterruptedException {
    if (process.isAlive() && !process.destroyForcibly().waitFor(2, TimeUnit.SECONDS))
      throw new IOException("VRlite 子进程未退出");
  }

  // 只提取验收结果，不转发邀请、身份、其他玩家聊天或原始错误消息。
  static JsonNode actorReport(BufferedReader input, boolean grab) throws IOException {
    JsonNode summary = null;
    boolean left = false;
    boolean invalid = false;
    try (input) {
      String line;
      while ((line = input.readLine()) != null) {
        try {
          var event = parse(line);
          switch (event.path("event").asText()) {
            case "left" -> left = true;
            case "error" -> invalid = true;
            case "summary" -> summary = event;
          }
        } catch (IllegalArgumentException e) {
          invalid = true; // 继续排空 stdout，避免子进程阻塞。
        }
      }
    }
    if (invalid || !left || summary == null || !summary.path("ok").booleanValue()
        || !summary.path("chat_verified").booleanValue() || summary.path("self_poses").asLong() < 1
        || (grab && !summary.path("grab_verified").booleanValue()))
      throw new IOException("VRlite Actor 验收证据不完整");
    return obj("actor_exit", 0, "transport", summary.path("transport").asText(),
        "self_poses", summary.path("self_poses").asLong(), "chat_verified", true,
        "grab_verified", summary.path("grab_verified").booleanValue(), "left", true);
  }

  static List<String> actorCommand(Map<String, String> opts, String invite) {
    var args = new ArrayList<>(List.of(Path.of(opts.get("actor")).toAbsolutePath().toString(),
        "--invite", invite, "--transport", "auto", "--identity-dir",
        Path.of(opts.get("identity-dir")).toAbsolutePath().toString(),
        "--name", "Harness", "--duration", "15s"));
    for (String key : List.of("chat", "grab"))
      if (opts.containsKey(key)) {
        args.add("--" + key);
        args.add(opts.get(key));
      }
    return args;
  }
}
