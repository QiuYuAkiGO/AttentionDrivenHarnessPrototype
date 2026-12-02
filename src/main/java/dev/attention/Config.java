package dev.attention;

import static dev.attention.Json.*;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

record Config(
    String provider,
    Endpoint scorer,
    Endpoint executor,
    int maxScoreBytes,
    String profile,
    long holdMs) {
  static final long DEMO_HOLD_MS = 500;
  static final long PREEMPT_COOLDOWN_MS = 30_000;

  boolean serial() {
    return profile.equals("serial");
  }

  List<Domain.Mode> modes() {
    return serial() ? List.of(Domain.Mode.BOUNDARY) : List.of(Domain.Mode.values());
  }

  Config(String provider, Endpoint scorer, Endpoint executor, int maxScoreBytes) {
    this(provider, scorer, executor, maxScoreBytes, "demo", DEMO_HOLD_MS);
  }

  record Endpoint(URI uri, String model, String secret) {
    boolean deepseek() {
      return "api.deepseek.com".equalsIgnoreCase(uri.getHost());
    }

    @Override
    public String toString() {
      return model + " @ " + uri;
    }
  }

  static Config load(String provider, Path file) throws Exception {
    return load(provider, file, null, "demo");
  }

  static Config load(String provider, Path file, String profile) throws Exception {
    return load(provider, file, profile, "production");
  }

  static Config load(String provider, Path file, String requestedProfile, String defaultProfile)
      throws Exception {
    Properties p = new Properties();
    if (file != null)
      try (var reader = Files.newBufferedReader(file)) {
        p.load(reader);
      }
    if (!Set.of("mock", "cloud").contains(provider))
      throw new IllegalArgumentException("provider 必须为 mock 或 cloud");
    String profile =
        requestedProfile == null
            ? get(p, "ATTENTION_SCHEDULER_PROFILE", defaultProfile)
            : requestedProfile;
    long hold =
        switch (profile) {
          case "serial" -> PREEMPT_COOLDOWN_MS;
          case "demo" -> DEMO_HOLD_MS;
          case "production" -> {
            int minutes = Integer.parseInt(get(p, "ATTENTION_DEBOUNCE_MINUTES", "2"));
            if (minutes < 1) throw new IllegalArgumentException("生产防抖窗口须为正整数分钟");
            yield java.time.Duration.ofMinutes(minutes).toMillis();
          }
          default -> throw new IllegalArgumentException("profile 取 serial、production 或 demo");
        };
    Endpoint executor = endpoint("EXEC", profile.equals("serial") ? "deepseek-flash" : "deepseek-v4-pro", p, provider);
    return new Config(
        provider,
        profile.equals("serial") ? executor : endpoint("SCORE", "deepseek-flash", p, provider),
        executor,
        Integer.parseInt(get(p, "ATTENTION_SCORE_MAX_BYTES", "0")),
        profile,
        hold);
  }

  private static Endpoint endpoint(String role, String model, Properties p, String provider)
      throws Exception {
    String prefix = "ATTENTION_" + role + "_";
    URI uri = URI.create(get(p, prefix + "URL", "https://api.deepseek.com/chat/completions"));
    String secret = "";
    if (provider.equals("cloud")) {
      secret = get(p, prefix + "KEY", "");
      if (secret.isBlank()) {
        String path = get(p, prefix + "KEY_FILE", get(p, "ATTENTION_KEY_FILE", ""));
        if (!path.isBlank()) {
          String content = Files.readString(Path.of(path)).strip();
          Matcher m = Pattern.compile("sk-[A-Za-z0-9_-]+").matcher(content);
          secret = m.find() ? m.group() : content;
        }
      }
      if (secret.isBlank() || secret.contains("\n"))
        throw new IllegalArgumentException("缺少 " + prefix + "KEY 或有效的 KEY_FILE");
    }
    String configuredModel = get(p, prefix + "MODEL", model);
    if ("api.deepseek.com".equalsIgnoreCase(uri.getHost())
        && "deepseek-v4.1-flash".equalsIgnoreCase(configuredModel)) configuredModel = "deepseek-flash";
    return new Endpoint(uri, configuredModel, secret);
  }

  private static String get(Properties p, String k, String fallback) {
    return System.getenv().getOrDefault(k, p.getProperty(k, fallback));
  }

  ModelDriver driver() {
    return provider.equals("cloud") ? new CloudModels(this) : new MockModels();
  }

  Object publicConfig() {
    return obj(
        "provider",
        provider,
        "scorer",
        scorer.toString(),
        "executor",
        executor.toString(),
        "maxScoreBytes",
        maxScoreBytes,
        "profile",
        profile,
        "holdMs",
        holdMs);
  }
}
