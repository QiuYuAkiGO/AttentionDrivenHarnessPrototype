package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TransportRetryTest {
  @TempDir Path dir;

  @Test
  void aTransientScoreAndInterruptedBodyRetryWithTheSamePayloadAndCommitOnce() throws Exception {
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
    var scores = new CopyOnWriteArrayList<String>();
    var executions = new CopyOnWriteArrayList<String>();
    try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
      server.setExecutor(pool);
      server.createContext(
          "/",
          x -> {
            try (x) {
              String raw = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
              var body = parse(raw);
              int code = 200;
              String value;
              if (!body.path("stream").asBoolean()) {
                scores.add(raw);
                if (scores.size() == 1) {
                  code = 503;
                  value = "temporarily busy";
                } else
                  value =
                      str(
                          obj(
                              "choices",
                              List.of(
                                  obj(
                                      "message",
                                      obj("content", str(new Score(50, 50, "ok", Times.EMPTY)))))));
              } else {
                executions.add(raw);
                String answer =
                    executions.size() == 1
                        ? "abandoned"
                        : str(new Step("x", "notify", 0, "done", new Checkpoint("ok", "", "done")));
                value =
                    "data: "
                        + str(obj("choices", List.of(obj("delta", obj("content", answer)))))
                        + "\n\n";
                if (executions.size() > 1) value += "data: [DONE]\n\n";
              }
              byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
              x.sendResponseHeaders(code, bytes.length);
              x.getResponseBody().write(bytes);
            }
          });
      server.start();
      var ep =
          new Config.Endpoint(
              URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/"),
              "local",
              "test");
      var cfg = new Config("cloud", ep, ep, 0);
      try (var e =
          new Engine(
              cfg, Mode.INTERRUPT, Scenes.GENERAL, Scenes.BASE, new Ledger(dir), cfg.driver())) {
        e.arrive(Scenes.materialize(Scenes.event("x", "task", "test"), e.now()));
        for (int i = 0; i < 300 && !e.settled(); i++) {
          Thread.sleep(10);
          e.tick(10);
        }
        assertTrue(e.settled());
        assertEquals(2, scores.size());
        assertEquals(scores.getFirst(), scores.getLast());
        assertEquals(2, executions.size());
        assertEquals(executions.getFirst(), executions.getLast());
        assertEquals(1, e.ledger.actions().size());
        assertEquals("done", e.ledger.actions().getFirst().value());
        assertEquals(1, e.after(0).stream().filter(t -> t.kind().equals("draft_started")).count());
        assertTrue(
            e.after(0).stream()
                .anyMatch(
                    t ->
                        t.kind().equals("execution_retry")
                            && t.data().path("draft").asText().equals("abandoned")));
        assertTrue(e.after(0).stream().anyMatch(t -> t.kind().equals("score_retry")));
      } finally {
        server.stop(0);
        pool.shutdownNow();
      }
    }
  }
}
