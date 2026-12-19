package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.SQLException;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

final class Studio implements AutoCloseable {
  private final Config cfg;
  private final Path dir;
  private final HttpServer http;
  private final ScheduledExecutorService clock = Executors.newSingleThreadScheduledExecutor();
  private final Map<String, Session> runs = new ConcurrentHashMap<>();
  private final ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor();
  private volatile boolean closed;

  private static final class Session {
    final Engine engine;
    final Scenes.Script script;
    final Path dir;
    long last = System.nanoTime();
    boolean exported;

    Session(Engine e, Scenes.Script script, Path dir) {
      engine = e;
      this.script = script;
      this.dir = dir;
    }

    void tick() throws IOException {
      synchronized (engine) {
        long current = System.nanoTime(), delta = (current - last) / 1_000_000;
        last += delta * 1_000_000;
        engine.tick(delta);
        if (script != null) script.pump(engine);
        if (!exported && engine.settled() && (script == null || script.done())) {
          engine.export(dir);
          exported = true;
        }
      }
    }
  }

  Studio(Config cfg, Path dir, int port) throws IOException {
    this.cfg = cfg;
    this.dir = dir;
    http = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
    http.createContext("/", this::route);
    http.setExecutor(requests);
  }

  int port() {
    return http.getAddress().getPort();
  }

  void start() {
    http.start();
    clock.scheduleWithFixedDelay(
        () -> {
          for (var s : runs.values())
            try {
              s.tick();
            } catch (Exception e) {
              System.err.println("演示时钟 " + e.getMessage());
            }
        },
        0,
        40,
        TimeUnit.MILLISECONDS);
  }

  private record Reply(int status, ObjectNode body) {}

  /** 串行模式只把状态校验和修改放在同一个临界区。 */
  private Reply post(String path, ObjectNode data) throws IOException, SQLException {
    String[] parts = path.split("/");
    String target = parts.length >= 4 ? parts[3] : null;
    if (!cfg.serial()) return mutate(path, parts, data);
    synchronized (runs) {
      for (var entry : runs.entrySet()) {
        if (entry.getKey().equals(target)) continue;
        Session s = entry.getValue();
        synchronized (s.engine) {
          if (!s.engine.settled() || (s.script != null && !s.script.done()))
            return new Reply(409, obj("error", "当前串行运行仍有待办，请在本次运行中投递事件"));
        }
      }
      return mutate(path, parts, data);
    }
  }

  private Reply mutate(String path, String[] parts, ObjectNode data) throws IOException, SQLException {
    if (path.equals("/api/runs")) {
      return createRun(data);
    }
    Session session = parts.length >= 5 && parts[2].equals("runs") ? runs.get(parts[3]) : null;
    if (session == null) return new Reply(404, obj("error", "运行不存在"));
    Engine e = session.engine;
    return switch (parts[4]) {
      case "events" -> {
        synchronized (e) {
          if (!data.hasNonNull("id")) data.put("id", UUID.randomUUID().toString());
          Task prior = e.tasks.get(data.path("id").asText());
          e.arrive(Scenes.materialize(data, prior == null ? e.now() : prior.event.receivedAt()));
          session.exported = false;
        }
        yield new Reply(201, obj("id", data.get("id")));
      }
      case "advance" -> {
        long ms = data.path("millis").asLong(-1);
        if (ms < 1 || ms > 86_400_000) throw new IllegalArgumentException("推进范围为 1 毫秒至 24 小时");
        e.jump(ms);
        yield new Reply(200, e.state());
      }
      default -> new Reply(404, obj("error", "接口不存在"));
    };
  }

  private void route(HttpExchange x) {
    try (x) {
      try {
        String path = x.getRequestURI().getPath();
        if (!path.startsWith("/api/")) {
          asset(x, path);
          return;
        }
        String verb = x.getRequestMethod();
        if (path.equals("/api/cases") && verb.equals("GET")) {
          json(
              x,
              200,
              obj(
                  "provider",
                  cfg.provider(),
                  "profile",
                  cfg.profile(),
                  "holdMs",
                  cfg.holdMs(),
                  "cases",
                  Scenes.catalog(cfg).stream()
                      .map(c -> obj("id", c.id(), "title", c.title()))
                      .toList()));
          return;
        }
        if (verb.equals("POST")) {
          var reply = post(path, body(x));
          json(x, reply.status(), reply.body());
          return;
        }
        String[] parts = path.split("/");
        if (parts.length < 4 || !parts[2].equals("runs") || !runs.containsKey(parts[3])) {
          json(x, 404, obj("error", "运行不存在"));
          return;
        }
        var s = runs.get(parts[3]);
        Engine e = s.engine;
        String op = parts.length == 4 ? "state" : parts[4];
        switch (verb + " " + op) {
          case "GET state" -> json(x, 200, e.state());
          case "GET trace" -> json(x, 200, e.after(0));
          case "GET stream" -> stream(x, e);
          default -> json(x, 404, obj("error", "接口不存在"));
        }
      } catch (Exception e) {
        if (x.getResponseCode() == -1)
          json(x, 400, obj("error", Objects.toString(e.getMessage(), "请求错误")));
      }
    } catch (IOException ignored) {
      /* Browser disconnected. */
    }
  }

  private Reply createRun(ObjectNode data) throws IOException, SQLException {
    String id = UUID.randomUUID().toString();
    Mode mode = cfg.serial() ? Mode.BOUNDARY
        : Mode.valueOf(data.path("mode").asText("INTERRUPT").toUpperCase(Locale.ROOT));
    String selected = data.path("scenario").asText(cfg.serial() ? "manual" : "desk");
    Scenes.Scene scene =
        selected.equals("manual")
            ? null
            : Scenes.catalog(cfg).stream()
                .filter(c -> c.id().equals(selected))
                .findFirst()
                .orElseThrow()
                .variants()
                .getFirst();
    Profile user =
        scene != null
            ? scene.user()
            : new Profile(data.path("goal").asText("处理用户的待办与提醒"), List.of(), "Asia/Shanghai");
    Path folder = dir.resolve(id);
    var e =
        new Engine(
            cfg,
            mode,
            user,
            scene == null ? Instant.now() : scene.start(),
            new Ledger(folder),
            cfg.driver());
    var session = new Session(e, scene == null ? null : new Scenes.Script(scene), folder);
    synchronized (e) {
      if (session.script != null) session.script.pump(e);
    }
    runs.put(id, session);
    return new Reply(201, obj("id", id, "state", e.state()));
  }

  private static ObjectNode body(HttpExchange x) throws IOException {
    byte[] bytes = x.getRequestBody().readNBytes(262145);
    if (bytes.length > 262144) throw new IllegalArgumentException("事件正文过长");
    var data = M.readTree(bytes);
    if (!(data instanceof ObjectNode object)) throw new IllegalArgumentException("请求正文须为 JSON 对象");
    return object;
  }

  private static void json(HttpExchange x, int code, Object value) throws IOException {
    byte[] bytes = M.writeValueAsBytes(value);
    x.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
    x.sendResponseHeaders(code, bytes.length);
    x.getResponseBody().write(bytes);
  }

  private static void asset(HttpExchange x, String path) throws IOException {
    String file =
        switch (path) {
          case "/" -> "index.html";
          case "/studio.css" -> "studio.css";
          case "/studio.js" -> "studio.js";
          default -> null;
        };
    if (file == null) {
      json(x, 404, obj("error", "资源不存在"));
      return;
    }
    try (var in = Studio.class.getResourceAsStream("/studio/" + file)) {
      byte[] bytes = Objects.requireNonNull(in).readAllBytes();
      String mime =
          file.endsWith("css") ? "text/css" : file.endsWith("js") ? "text/javascript" : "text/html";
      x.getResponseHeaders().set("Content-Type", mime + "; charset=utf-8");
      x.sendResponseHeaders(200, bytes.length);
      x.getResponseBody().write(bytes);
    }
  }

  private void stream(HttpExchange x, Engine e) throws IOException, InterruptedException {
    x.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
    x.getResponseHeaders().set("Cache-Control", "no-cache");
    x.sendResponseHeaders(200, 0);
    long cursor = 0;
    String previous = x.getRequestHeaders().getFirst("Last-Event-ID");
    if (previous != null)
      try {
        cursor = Long.parseLong(previous);
      } catch (NumberFormatException ignored) {
      }
    OutputStream out = x.getResponseBody();
    while (!closed) {
      ObjectNode snapshot;
      List<Trace> entries;
      synchronized (e) {
        entries = e.after(cursor);
        snapshot = e.state();
      }
      if (!entries.isEmpty()) cursor = entries.getLast().seq();
      String packet =
          "id: " + cursor + "\ndata: " + str(obj("state", snapshot, "entries", entries)) + "\n\n";
      out.write(packet.getBytes(StandardCharsets.UTF_8));
      out.flush();
      Thread.sleep(200);
    }
  }

  public void close() {
    closed = true;
    http.stop(0);
    clock.shutdownNow();
    requests.shutdownNow();
    for (var s : runs.values()) s.engine.close();
  }
}
