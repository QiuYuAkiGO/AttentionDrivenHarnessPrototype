package dev.attention;

import static dev.attention.Domain.*;
import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class ReplayTest {
  @TempDir Path dir;

  @ParameterizedTest
  @EnumSource(Mode.class)
  void everyPublicAndGeneratedCaseHasVerifiableExternalResults(Mode mode) throws Exception {
    var cases = new ArrayList<>(Scenes.fixed());
    cases.addAll(Scenes.generated(912345));
    for (var c : cases) {
      var result = Replay.run(Config.load("mock", null), mode, c, dir.resolve(c.id()));
      assertTrue(result.path("passed").asBoolean(), () -> c.id() + " " + result);
    }
  }

  @Test
  void recordedScoresAndReadyTimesAreSharedAcrossModes() throws Exception {
    var cfg = Config.load("mock", null);
    var c = Scenes.fixed().getFirst();
    Replay.run(cfg, Mode.INTERRUPT, c, dir.resolve("source"));
    var source = dir.resolve("source/variant-1/trace.jsonl");
    for (var mode : Mode.values()) {
      var target = dir.resolve(mode.name());
      var controlled = Replay.recording(cfg, source, target, mode);
      assertTrue(controlled.path("comparable").asBoolean(), controlled::toString);
      assertEquals(1, controlled.path("switches").size());
      assertEquals(scoreTimes(source), scoreTimes(target.resolve("trace.jsonl")));
      var state = M.readTree(target.resolve("state.json").toFile());
      assertEquals(8, state.path("actions").size());
    }
  }

  private static Map<String, Long> scoreTimes(Path p) throws Exception {
    var result = new TreeMap<String, Long>();
    try (var lines = Files.lines(p)) {
      for (var t : lines.map(Json::parse).toList())
        if ("score_result".equals(t.path("kind").asText()))
          result.put(
              t.path("eventId").asText() + "/" + t.at("/data/revision").asInt(),
              t.path("elapsedMs").asLong());
    }
    return result;
  }

  @Test
  void frozenEvaluationAcceptsSixExternalCasesLaterAndKeepsMockOutOfFormalResults()
      throws Exception {
    var cfg = Config.load("mock", null);
    Path dest = dir.resolve("study");
    Evaluation.run(cfg, dest, "all", null, 4, 84L);
    var partial = M.readTree(dest.resolve("summary.json").toFile());
    assertEquals(72, partial.path("run").asInt());
    assertFalse(partial.path("formalPassed").asBoolean());
    assertThrows(
        IllegalArgumentException.class, () -> Evaluation.run(cfg, dest, "public", null, 1, 85L));
    Path pack = dir.resolve("pack.json");
    Json.write(pack, obj("cases", Scenes.fixed()));
    Evaluation.run(cfg, dest, "team", pack, 4, 84L);
    var all = M.readTree(dest.resolve("summary.json").toFile());
    assertEquals(108, all.path("passed").asInt());
    assertFalse(all.path("formalPassed").asBoolean());
    Evaluation.run(cfg, dest, "team", pack, 2, 84L);
    assertEquals(108, M.readTree(dest.resolve("summary.json").toFile()).path("run").asInt());
    Json.write(pack, obj("cases", List.of(Scenes.fixed().getFirst())));
    assertThrows(IllegalArgumentException.class, () -> Scenes.readPack(pack));
  }

  @Test
  void studioServesAssetsAndAcceptsManualEventAndClockAdvance() throws Exception {
    var client = HttpClient.newHttpClient();
    try (var server = new Studio(Config.load("mock", null), dir, 0)) {
      server.start();
      String root = "http://127.0.0.1:" + server.port();
      for (String asset : List.of("/", "/studio.css", "/studio.js", "/api/cases"))
        assertEquals(
            200,
            client
                .send(
                    HttpRequest.newBuilder(URI.create(root + asset)).build(),
                    HttpResponse.BodyHandlers.ofString())
                .statusCode());
      var run = post(client, root + "/api/runs", obj("scenario", "manual", "mode", "boundary"));
      String api = root + "/api/runs/" + run.path("id").asText();
      post(client, api + "/events", obj("id", "once", "text", "请确认到达"));
      post(client, api + "/events", obj("id", "once", "text", "请确认到达"));
      post(client, api + "/advance", obj("millis", 60000));
      for (int i = 0; i < 100; i++) {
        var response =
            client.send(
                HttpRequest.newBuilder(URI.create(api)).build(),
                HttpResponse.BodyHandlers.ofString());
        if (parse(response.body()).path("actions").size() == 1) return;
        Thread.sleep(30);
      }
      fail("手动投递没有产生一个动作");
    }
  }

  private static com.fasterxml.jackson.databind.JsonNode post(
      HttpClient http, String uri, Object payload) throws Exception {
    var r =
        http.send(
            HttpRequest.newBuilder(URI.create(uri))
                .POST(HttpRequest.BodyPublishers.ofString(str(payload)))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertTrue(r.statusCode() < 300, r.body());
    return parse(r.body());
  }
}
