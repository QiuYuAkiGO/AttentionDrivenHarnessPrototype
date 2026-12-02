package dev.attention;

import static dev.attention.Domain.Mode;
import static dev.attention.Domain.Profile;
import static dev.attention.Json.obj;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/** Observation driver compiled alongside a frozen prototype JAR. */
public final class GroupChatProbe {
  private static final long TICK_MS = 20;

  public static void main(String[] args) throws Exception {
    if (args.length != 6) {
      throw new IllegalArgumentException("input.json out provider config-or-dash tailMs timeoutMs");
    }
    JsonNode input = Json.parse(Files.readString(Path.of(args[0])));
    Path output = Path.of(args[1]);
    var config = Config.load(args[2], args[3].equals("-") ? null : Path.of(args[3]), "serial");
    long tailMs = Long.parseLong(args[4]), timeoutMs = Long.parseLong(args[5]);
    var deliveries = input.required("deliveries");
    if (!deliveries.isArray() || deliveries.isEmpty() || tailMs < 0 || timeoutMs <= tailMs) {
      throw new IllegalArgumentException("需要投递记录，超时须大于观察窗口");
    }
    var user = new Profile("你是群里的个人助理，根据群成员的请求在群内给出有用的中文回复。",
        List.of(), "Asia/Shanghai");
    Files.createDirectories(output);
    try (var engine = new Engine(config, Mode.BOUNDARY, user, Instant.parse(input.required("start").asText()),
        new Ledger(output), config.driver())) {
      int cursor = 0;
      long lastDelivery = 0, wallStart = System.nanoTime();
      boolean cloud = config.provider().equals("cloud");
      while (true) {
        long wait;
        synchronized (engine) {
          long now = engine.elapsed();
          while (cursor < deliveries.size() && deliveries.get(cursor).required("atMs").longValue() <= now) {
            JsonNode delivery = deliveries.get(cursor++);
            if (delivery.has("typing")) {
              engine.log("lab_typing", null, obj("typing", delivery.required("typing")));
            } else {
              engine.arrive(Scenes.materialize((ObjectNode) delivery.required("event"), engine.now()));
            }
            lastDelivery = now;
          }
          boolean inputComplete = cursor == deliveries.size();
          if (inputComplete && now - lastDelivery >= tailMs
              && (engine.settled() || now - lastDelivery >= timeoutMs)) {
            engine.export(output);
            Json.write(output.resolve("run.json"), obj("configuration", config.publicConfig(),
                "allDelivered", inputComplete, "settled", engine.settled(), "lastDeliveryMs", lastDelivery,
                "endMs", now, "tailMs", tailMs, "timeoutMs", timeoutMs, "clock", cloud ? "wall" : "virtual"));
            return;
          }
          wait = inputComplete ? TICK_MS
              : Math.min(TICK_MS, deliveries.get(cursor).required("atMs").longValue() - now);
        }
        if (cloud) {
          long intended = engine.elapsed() + wait;
          long remaining = intended - (System.nanoTime() - wallStart) / 1_000_000;
          if (remaining > 0) Thread.sleep(remaining);
          engine.tick(Math.max(0, (System.nanoTime() - wallStart) / 1_000_000 - engine.elapsed()));
        } else {
          engine.tick(wait);
        }
      }
    }
  }
}
