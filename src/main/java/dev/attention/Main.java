package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CountDownLatch;

/** Attention Harness 命令行入口，分发 Alpha 会话服务及现有的回放、评测和控制台命令。 */
public final class Main {
  /**
   * 根据首个参数分发子命令，并将其余参数交由对应入口解析。
   * @param args 子命令及其命令行参数
   * @throws Exception 子命令无法完成启动或运行时抛出
   */
  public static void main(String[] args) throws Exception {
    if (args.length == 0 || args[0].equals("help") || args[0].equals("--help")) {
      System.out.println(
          """
Attention Harness · Java 21
alpha    --config FILE
vrlite   --actor EXE --identity-dir DIR [--chat TEXT] [--grab PROP] (invite via stdin)
vrlite   --bridge EXE [--grab PROP | --chat TEXT | --status ACTION_ID]
vrlite   --body TEXT [--provider ollama [--model NAME] | --provider cloud [--config FILE]]
         or --body-plan FILE (validated ardy_motion arguments)
         [--python EXE] [--out NEW_DIR] [--body-actor EXE --identity-dir DIR] (invite via stdin)
serve    [--port 8765] [--provider mock|cloud] [--config FILE] [--profile serial|production|demo]
replay   [--case ID] [--mode both|boundary|interrupt] [--out DIR]
         [--recording trace.jsonl] [--provider mock|cloud] [--config FILE]
evaluate [--suite life|all|public|generated|team|stress|escalation] [--team PACK.json] [--out DIR]
         [--provider mock|cloud] [--config FILE] [--seed N]
example  --out public-example.json
Default: serial DeepSeek-V4.1-Flash, one inference at a time, 30-second cooldown. Eligible isCritical=true events switch immediately.
Legacy experiments: --profile production or --profile demo, with --mode or --parallel as appropriate.
""");
      return;
    }
    // Alpha 有独立的启动和错误输出契约，先分发再由其他子命令共用参数解析。
    if (args[0].equals("alpha")) {
      int exitCode = AlphaSession.run(args);
      if (exitCode != 0) System.exit(exitCode);
      return;
    }
    var opts = new HashMap<String, String>();
    for (int i = 1; i < args.length; i += 2) {
      if (!args[i].startsWith("--") || i + 1 == args.length)
        throw new IllegalArgumentException("参数须为 --名称 值");
      if (opts.put(args[i].substring(2), args[i + 1]) != null && args[0].equals("vrlite"))
        throw new IllegalArgumentException("重复的 VRlite 参数");
    }
    if (args[0].equals("vrlite")) {
      Vrlite.run(opts);
      return;
    }
    String cmd = args[0], provider = opts.getOrDefault("provider", "mock");
    String defaultProfile = "serial";
    if (cmd.equals("replay") && opts.containsKey("recording")) {
      try (var lines = Files.lines(Path.of(opts.get("recording")))) {
        var header = parse(lines.findFirst().orElseThrow());
        defaultProfile = header.path("data").path("profile").asText("demo");
      }
    }
    Config config =
        Config.load(
            provider,
            opts.containsKey("config") ? Path.of(opts.get("config")) : null,
            opts.get("profile"),
            defaultProfile);
    String stamp = Instant.now().toString().replace(":", "").replace(".", "-");
    Path out = Path.of(opts.getOrDefault("out", "runs/" + cmd + "-" + stamp)).toAbsolutePath();
    switch (cmd) {
      case "serve" -> {
        var studio = new Studio(config, out, Integer.parseInt(opts.getOrDefault("port", "8765")));
        studio.start();
        Runtime.getRuntime().addShutdownHook(new Thread(studio::close));
        System.out.println(
            "Attention Harness  http://127.0.0.1:" + studio.port() + "  " + provider);
        new CountDownLatch(1).await();
      }
      case "replay" -> {
        String selected = opts.getOrDefault("case", config.serial() ? Scenes.life().getFirst().id() : "desk");
        var question =
            Scenes.catalog(config).stream()
                .filter(c -> c.id().equals(selected))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("未知场景 " + selected));
        String m = opts.getOrDefault("mode", config.serial() ? "boundary" : "both");
        if (config.serial() && !m.equalsIgnoreCase("boundary"))
          throw new IllegalArgumentException("串行原型使用 --mode boundary，加急事件可立即撤销当前步骤");
        var modes =
            m.equalsIgnoreCase("both")
                ? List.of(Mode.values())
                : List.of(Mode.valueOf(m.toUpperCase(Locale.ROOT)));
        if (Files.exists(out))
          try (var paths = Files.list(out)) {
            if (paths.findAny().isPresent()) throw new IllegalArgumentException("回放需要空输出目录");
          }
        var results = new ArrayList<Object>();
        for (var mode : modes) {
          Path sub = out.resolve(mode.name());
          Files.createDirectories(sub);
          if (opts.containsKey("recording"))
            results.add(Replay.recording(config, Path.of(opts.get("recording")), sub, mode));
          else {
            var result = Replay.run(config, mode, question, sub);
            results.add(result);
            System.out.println(mode + " " + (result.path("passed").asBoolean() ? "PASS" : "FAIL"));
          }
        }
        Json.write(
            out.resolve("comparison.json"),
            obj("recording", opts.get("recording"), "results", results));
        System.out.println(out);
      }
      case "evaluate" -> {
        Evaluation.run(
            config,
            out,
            opts.getOrDefault("suite", config.serial() ? "life" : "all"),
            opts.containsKey("team") ? Path.of(opts.get("team")) : null,
            Integer.parseInt(opts.getOrDefault("parallel", config.serial() ? "1" : "4")),
            opts.containsKey("seed") ? Long.valueOf(opts.get("seed")) : null);
        System.out.println(out.resolve("report.md"));
      }
      case "example" -> Json.write(out, obj("cases", Scenes.fixed()));
      default -> throw new IllegalArgumentException("未知命令 " + cmd);
    }
  }
}
