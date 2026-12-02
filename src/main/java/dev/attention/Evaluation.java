package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.jar.*;

final class Evaluation {
  static final List<String> GROUPS = List.of("public", "generated", "team");
  static final List<String> COUNTERS =
      List.of(
          "duplicates",
          "staleCommits",
          "crossTask",
          "preemptions",
          "successfulResumptions",
          "discardedCharacters");

  private static String buildHash() throws Exception {
    Path location =
        Path.of(Evaluation.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    MessageDigest dig = MessageDigest.getInstance("SHA-256");
    if (Files.isRegularFile(location)) {
      try (var jar = new JarFile(location.toFile())) {
        var entries =
            jar.stream()
                .filter(e -> !e.isDirectory())
                .sorted(Comparator.comparing(JarEntry::getName))
                .toList();
        for (var e : entries) {
          dig.update(e.getName().getBytes(StandardCharsets.UTF_8));
          try (var in = jar.getInputStream(e)) {
            in.transferTo(new DigestOutputStream(OutputStream.nullOutputStream(), dig));
          }
        }
      }
    } else
      try (var files = Files.walk(location)) {
        for (var p : files.filter(Files::isRegularFile).sorted().toList()) {
          dig.update(location.relativize(p).toString().getBytes(StandardCharsets.UTF_8));
          dig.update(Files.readAllBytes(p));
        }
      }
    return HexFormat.of().formatHex(dig.digest());
  }

  static void run(Config cfg, Path dir, String suite, Path team, int parallel, Long seedOption)
      throws Exception {
    boolean supplemental = Set.of("life", "stress", "escalation").contains(suite);
    if (!suite.equals("all") && !GROUPS.contains(suite) && !supplemental)
      throw new IllegalArgumentException("suite 取 life/all/public/generated/team/stress/escalation");
    if (cfg.serial() && parallel != 1) throw new IllegalArgumentException("串行原型须使用 --parallel 1");
    if (parallel < 1 || parallel > 12) throw new IllegalArgumentException("parallel 取 1–12");
    Files.createDirectories(dir);
    try (var channel =
            java.nio.channels.FileChannel.open(
                dir.resolve(".evaluate.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE);
        var lock = channel.tryLock()) {
      if (lock == null) throw new IllegalArgumentException("此验收目录正在运行");
      var signature =
          obj(
              "build",
              buildHash(),
              "config",
              cfg.publicConfig(),
              "margin",
              Engine.SWITCH_MARGIN,
              "immediate",
              Engine.IMMEDIATE_MARGIN,
              "holdMs",
              cfg.holdMs(),
              "rounds",
              3);
      if (supplemental) signature.put("suite", suite);
      Path freezeFile = dir.resolve("freeze.json");
      long seed;
      if (Files.exists(freezeFile)) {
        JsonNode frozen = M.readTree(freezeFile.toFile());
        if (!frozen.path("signature").equals(parse(str(signature))))
          throw new IllegalArgumentException("冻结版本或模型配置有变，请使用新的验收目录");
        seed = frozen.path("seed").asLong();
        if (seedOption != null && seedOption != seed)
          throw new IllegalArgumentException("种子与冻结记录不同");
      } else {
        seed = seedOption == null ? new SecureRandom().nextLong() : seedOption;
        Json.write(
            freezeFile, obj("signature", signature, "seed", seed, "frozenAt", Instant.now()));
      }
      Path executable =
          Path.of(Evaluation.class.getProtectionDomain().getCodeSource().getLocation().toURI());
      Path archive = dir.resolve("frozen-harness.jar");
      if (cfg.provider().equals("cloud")
          && Files.isRegularFile(executable)
          && !Files.exists(archive)) Files.copy(executable, archive);
      for (String group : supplemental ? List.of(suite) : GROUPS) {
        if (!suite.equals("all") && !group.equals(suite)) continue;
        List<Scenes.Case> cases;
        if (group.equals("life")) cases = Scenes.life();
        else if (group.equals("stress")) cases = Scenes.stress();
        else if (group.equals("escalation")) cases = Scenes.escalation();
        else if (group.equals("public")) cases = Scenes.fixed();
        else if (group.equals("generated")) cases = Scenes.generated(seed);
        else {
          if (team == null) {
            if (suite.equals("team")) throw new IllegalArgumentException("请用 --team 指定团队封存题包");
            continue;
          }
          cases = Scenes.readPack(team);
        }
        Path manifest = dir.resolve(group + "-cases.json");
        var canonical = parse(str(cases));
        if (Files.exists(manifest) && !M.readTree(manifest.toFile()).equals(canonical))
          throw new IllegalArgumentException("题包与已封存内容不同");
        if (!Files.exists(manifest)) Json.write(manifest, cases);
        runGroup(cfg, dir, group, cases, parallel);
        if (supplemental) StressReport.write(dir, cfg, group, cases);
        else report(dir, cfg);
      }
      if (!supplemental) report(dir, cfg);
    }
  }

  private static void runGroup(
      Config cfg, Path dir, String group, List<Scenes.Case> cases, int parallel) throws Exception {
    try (var pool = Executors.newFixedThreadPool(parallel)) {
      var jobs = new ArrayList<Future<?>>();
      for (int n = 1; n <= 3; n++)
        for (var c : cases)
          for (var mode : cfg.modes()) {
            Path resultDir =
                dir.resolve(group).resolve(mode.name()).resolve(c.id()).resolve("round-" + n);
            if (Files.exists(resultDir.resolve("result.json"))) continue;
            jobs.add(
                pool.submit(
                    () -> {
                      Files.createDirectories(resultDir.getParent());
                      Path attempt = Files.createTempDirectory(resultDir.getParent(), ".attempt-");
                      var result = Replay.run(cfg, mode, c, attempt);
                      Files.move(attempt, resultDir, StandardCopyOption.ATOMIC_MOVE);
                      System.out.println(
                          group
                              + " "
                              + mode
                              + " "
                              + c.id()
                              + " "
                              + resultDir.getFileName()
                              + " "
                              + (result.path("passed").asBoolean() ? "PASS" : "FAIL"));
                      return null;
                    }));
          }
      for (var job : jobs) job.get();
    }
  }

  static ObjectNode report(Path dir, Config cfg) throws IOException {
    var groups = new ArrayList<ObjectNode>();
    var failures = new ArrayList<ObjectNode>();
    var rows = new ArrayList<String>();
    int trials = 0, passes = 0;
    var byQueue = new TreeMap<Integer, List<JsonNode>>();
    var waits = new ArrayList<Long>();
    var counters = new TreeMap<String, Long>();
    var modes = new EnumMap<Mode, ModeStats>(Mode.class);
    boolean gates = true;
    for (String group : GROUPS)
      for (Mode mode : cfg.modes()) {
        var base = dir.resolve(group).resolve(mode.name());
        var stats = modes.computeIfAbsent(mode, ignored -> new ModeStats());
        int total = 0, passed = 0, witnessRuns = 0;
        boolean allWitness = true;
        if (Files.isDirectory(base))
          try (var files = Files.walk(base, 3)) {
            for (var file :
                files
                    .filter(
                        p ->
                            p.getFileName().toString().equals("result.json")
                                && !p.toString().contains(".attempt-"))
                    .sorted()
                    .toList()) {
              var r = M.readTree(file.toFile());
              total++;
              if (r.path("passed").asBoolean()) passed++;
              else
                failures.add(
                    obj(
                        "case",
                        r.path("id"),
                        "traceDir",
                        dir.relativize(file.getParent()).toString(),
                        "reasons",
                        r.path("variants").findValues("errors")));
              for (var v : r.path("variants")) {
                for (String k : COUNTERS) counters.merge(k, v.path(k).asLong(), Long::sum);
                stats.add(v);
                if (v.path("witnessRequired").asBoolean()) {
                  witnessRuns++;
                  allWitness &= v.path("witnessPassed").asBoolean();
                }
                for (var s : v.path("scoreSamples"))
                  byQueue
                      .computeIfAbsent(s.path("queueLength").asInt(), i -> new ArrayList<>())
                      .add(s);
                for (var w : v.path("firstUseful")) waits.add(w.path("latencyMs").asLong());
              }
            }
          }
        boolean pass =
            total == 18
                && passed >= 17
                && allWitness
                && (!group.equals("public") || witnessRuns >= 3);
        gates &= pass;
        trials += total;
        passes += passed;
        groups.add(
            obj(
                "group",
                group,
                "mode",
                mode,
                "passed",
                passed,
                "run",
                total,
                "required",
                18,
                "gate",
                pass,
                "witnessRuns",
                witnessRuns,
                "witnessPassed",
                allWitness));
        rows.add(
            "- "
                + group
                + " / "
                + mode
                + "　"
                + passed
                + " / "
                + total
                + " 场通过，"
                + (total == 0 ? "待验收" : pass ? "达标" : "未达标"));
      }
    gates &=
        counters.getOrDefault("duplicates", 0L)
                + counters.getOrDefault("staleCommits", 0L)
                + counters.getOrDefault("crossTask", 0L)
            == 0;
    var latency = new ArrayList<ObjectNode>();
    for (var entry : byQueue.entrySet()) {
      var xs = entry.getValue();
      latency.add(
          obj(
              "queueLength",
              entry.getKey(),
              "samples",
              xs.size(),
              "medianInputBytes",
              percentile(xs.stream().map(s -> s.path("bytes").asLong()).toList(), .5),
              "medianScoreMs",
              percentile(xs.stream().map(s -> s.path("latencyMs").asLong()).toList(), .5)));
    }
    int planned = GROUPS.size() * 18 * cfg.modes().size();
    String status =
        !cfg.provider().equals("cloud") ? "模拟回放" : trials < planned ? "部分验收" : gates ? "通过" : "未通过";
    var result =
        obj(
            "provider",
            cfg.provider(),
            "status",
            status,
            "formalPassed",
            cfg.provider().equals("cloud") && gates,
            "run",
            trials,
            "passed",
            passes,
            "planned",
            planned,
            "groups",
            groups,
            "counters",
            counters,
            "firstUsefulMedianMs",
            percentile(waits, .5),
            "firstUsefulP95Ms",
            percentile(waits, .95),
            "scoreByQueue",
            latency,
            "failures",
            failures,
            "byMode",
            modes.entrySet().stream()
                .map(entry -> entry.getValue().result(entry.getKey()))
                .toList());
    Json.write(dir.resolve("summary.json"), result);
    String report =
        "# 注意力调度验收报告\n\n"
            + status
            + " · "
            + passes
            + " / "
            + trials
            + " 场通过，计划 " + planned + " 场。\n\n"
            + String.join("\n", rows)
            + "\n\n## 观测\n\n首个用户结果中位延迟 "
            + percentile(waits, .5)
            + " ms，P95 "
            + percentile(waits, .95)
            + " ms。抢占后成功恢复 "
            + counters.getOrDefault("successfulResumptions", 0L)
            + " / "
            + counters.getOrDefault("preemptions", 0L)
            + " 次，废弃草稿 "
            + counters.getOrDefault("discardedCharacters", 0L)
            + " 个字符。\n\n重复动作 "
            + counters.getOrDefault("duplicates", 0L)
            + "，失焦提交 "
            + counters.getOrDefault("staleCommits", 0L)
            + "，串任务写入 "
            + counters.getOrDefault("crossTask", 0L)
            + "。\n";
    report += "\n## 抢占模式\n";
    for (var entry : modes.entrySet()) {
      var m = entry.getValue().result(entry.getKey());
      report +=
          "\n- "
              + entry.getKey()
              + "　候选领先至接手中位 "
              + m.path("leadToDispatchMedianMs")
              + " ms，至首个结果中位 "
              + m.path("leadToUsefulMedianMs")
              + " ms，成功恢复 "
              + m.path("successfulResumptions")
              + " / "
              + m.path("preemptions")
              + " 次，废弃 "
              + m.path("discardedCharacters")
              + " 个字符。";
    }
    report += "\n";
    if (!failures.isEmpty())
      report +=
          "\n## 失败样例\n\n"
              + String.join(
                  "\n",
                  failures.stream()
                      .map(f -> "- " + f.path("traceDir").asText() + "　" + f.path("reasons"))
                      .toList())
              + "\n";
    Files.writeString(dir.resolve("report.md"), report);
    return result;
  }

  private static final class ModeStats {
    final List<Long> waits = new ArrayList<>(),
        dispatch = new ArrayList<>(),
        useful = new ArrayList<>();
    long preemptions, resumed, discarded;

    void add(JsonNode variant) {
      for (var w : variant.path("firstUseful")) waits.add(w.path("latencyMs").asLong());
      for (var h : variant.path("handoffs")) {
        dispatch.add(h.path("leadToDispatchMs").asLong());
        useful.add(h.path("leadToUsefulMs").asLong());
      }
      preemptions += variant.path("preemptions").asLong();
      resumed += variant.path("successfulResumptions").asLong();
      discarded += variant.path("discardedCharacters").asLong();
    }

    ObjectNode result(Mode mode) {
      return obj(
          "mode",
          mode,
          "firstUsefulMedianMs",
          percentile(waits, .5),
          "leadToDispatchMedianMs",
          percentile(dispatch, .5),
          "leadToUsefulMedianMs",
          percentile(useful, .5),
          "handoffs",
          dispatch.size(),
          "preemptions",
          preemptions,
          "successfulResumptions",
          resumed,
          "discardedCharacters",
          discarded);
    }
  }

  private static long percentile(List<Long> values, double p) {
    if (values.isEmpty()) return 0;
    var sorted = values.stream().sorted().toList();
    return sorted.get((int) Math.ceil(p * sorted.size()) - 1);
  }
}
