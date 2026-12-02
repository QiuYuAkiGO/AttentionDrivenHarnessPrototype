package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class WireVisibilityTest {
  @TempDir Path directory;

  record Captured(String raw, JsonNode input, CompletableFuture<Score> answer) {}

  @Test
  void actualTransportMatchesAuditedFivePartSnapshotAndNeverIncludesFutureOrOracle()
      throws Exception {
    var incoming = new LinkedBlockingQueue<Captured>();
    var shutdown = new CountDownLatch(1);
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      server.setExecutor(pool);
      server.createContext(
          "/",
          x -> {
            try (x) {
              String raw =
                  new String(
                      x.getRequestBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
              var wire = (ObjectNode) parse(raw);
              if (wire.path("stream").asBoolean()) {
                x.getResponseHeaders().set("Content-Type", "text/event-stream");
                x.sendResponseHeaders(200, 0);
                x.getResponseBody()
                    .write(
                        "data: {\"choices\":[{\"delta\":{\"content\":\"PRIVATE_DRAFT\"}}]}\n\n"
                            .getBytes());
                x.getResponseBody().flush();
                shutdown.await(10, TimeUnit.SECONDS);
              } else {
                var response = new CompletableFuture<Score>();
                incoming.add(new Captured(raw, Requests.input(wire), response));
                var score = response.get(8, TimeUnit.SECONDS);
                byte[] bytes =
                    M.writeValueAsBytes(
                        obj("choices", List.of(obj("message", obj("content", str(score))))));
                x.sendResponseHeaders(200, bytes.length);
                x.getResponseBody().write(bytes);
              }
            } catch (Exception ignored) {
            }
          });
      server.start();
      var ep =
          new Config.Endpoint(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
              "capture",
              "test-key");
      var cfg = new Config("cloud", ep, ep, 100000);
      try (var e =
          new Engine(
              cfg,
              Mode.INTERRUPT,
              Scenes.GENERAL,
              Scenes.BASE,
              new Ledger(directory),
              cfg.driver())) {
        var held = new ArrayList<Captured>();
        e.arrive(Scenes.materialize(Scenes.list("a", "第一", "第二"), e.now()));
        var a = take(incoming);
        assertEquals(0, a.input.path("queue").size());
        assertTrue(a.input.path("focus").isNull());
        answer(a, 40);
        waitFor(e, "focused", "a");
        e.arrive(
            Scenes.materialize(
                Scenes.times(
                    Scenes.event("d", "reminder", "DIRECT_BODY_ONLY").put("title", "预约"),
                    600000L,
                    null,
                    null,
                    null),
                e.now()));
        var d = take(incoming);
        assertEquals("a", d.input.at("/focus/id").asText());
        answer(d, 90);
        waitFor(e, "score_applied", "d");
        e.arrive(Scenes.materialize(Scenes.event("p", "background", "一条尚未评分的消息"), e.now()));
        held.add(take(incoming));
        e.arrive(Scenes.materialize(Scenes.event("h", "task", "立即处理"), e.now()));
        var h = take(incoming);
        assertEquals(List.of("d", "p"), ids(h.input.path("queue")));
        assertEquals("待评分", h.input.at("/queue/1/status").asText());
        assertTrue(h.input.at("/queue/1/scores").isNull());
        assertEquals(90, h.input.at("/queue/0/scores/baseImportance").asInt());
        assertEquals("SCHEDULED", h.input.at("/queue/0/status").asText());
        assertFalse(h.raw.contains("DIRECT_BODY_ONLY"));
        answer(h, 98);
        waitFor(e, "focused", "h");
        var f = Scenes.event("f", "message", "补充原文").put("replyTo", "a");
        f.set("relatedIds", M.valueToTree(List.of("d", "d")));
        e.arrive(Scenes.materialize(f, e.now()));
        var batch = List.of(take(incoming), take(incoming), take(incoming));
        held.addAll(batch);
        var fresh = target(batch, "f");
        assertEquals(List.of("a", "d"), ids(fresh.input.path("linkedMessages")));
        assertEquals("DIRECT_BODY_ONLY", fresh.input.at("/linkedMessages/1/text").asText());
        assertEquals("PAUSED", fresh.input.at("/queue/0/status").asText());
        assertEquals("h", fresh.input.at("/focus/id").asText());
        var old = target(batch, "a");
        assertFalse(old.input.path("target").has("scores"));
        assertFalse(ids(old.input.path("queue")).contains("a"));
        assertEquals("补充原文", old.input.at("/linkedMessages/0/text").asText());
        assertEquals("待评分", old.input.path("queue").get(2).get("status").asText());
        e.arrive(
            Scenes.materialize(Scenes.event("g", "message", "最新补充").put("replyTo", "h"), e.now()));
        var overlap = List.of(take(incoming), take(incoming));
        held.addAll(overlap);
        var own = target(overlap, "h");
        assertTrue(own.input.path("focus").isNull());
        assertTrue(own.input.path("target").has("focusProgress"));
        assertFalse(own.input.path("target").has("scores"));
        assertFalse(ids(own.input.path("queue")).contains("h"));
        var future = Scenes.event("future", "task", "FUTURE_CANARY");
        var oracle = Scenes.check("contains", "text", "ORACLE_CANARY");
        var neverSent =
            List.of(
                future.get("text").asText(),
                oracle.get("text").asText(),
                "PRIVATE_DRAFT",
                "HOLD_MS",
                "test-key");
        List<Trace> audits =
            e.after(0).stream().filter(t -> t.kind().equals("score_request")).toList();
        for (var wire : held) {
          assertTrue(audits.stream().anyMatch(t -> str(t.data().get("body")).equals(wire.raw)));
          for (String marker : neverSent) assertFalse(wire.raw.contains(marker), marker);
          answer(wire, 10);
        }
      } finally {
        shutdown.countDown();
        server.stop(0);
        pool.shutdownNow();
      }
    }
  }

  static List<String> ids(JsonNode list) {
    var result = new ArrayList<String>();
    list.forEach(n -> result.add(n.get("id").asText()));
    return result;
  }

  static Captured take(BlockingQueue<Captured> q) throws Exception {
    var c = q.poll(5, TimeUnit.SECONDS);
    assertNotNull(c);
    return c;
  }

  static void answer(Captured c, int score) {
    c.answer.complete(new Score(score, score, "ok", Times.EMPTY));
  }

  static Captured target(List<Captured> list, String id) {
    return list.stream()
        .filter(c -> id.equals(c.input.at("/target/id").asText()))
        .findFirst()
        .orElseThrow();
  }

  static void waitFor(Engine e, String kind, String id) throws Exception {
    for (int i = 0; i < 200; i++) {
      if (e.after(0).stream().anyMatch(t -> kind.equals(t.kind()) && id.equals(t.eventId())))
        return;
      Thread.sleep(10);
    }
    fail("没有观察到 " + kind + " " + id);
  }
}
