package dev.attention;

import static dev.attention.Json.*;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class VrliteTest {
  private final List<JsonNode> requests = new ArrayList<>();
  private final List<String> methods = new ArrayList<>(List.of("world.snapshot", "control.acquire",
      "prop.grab", "chat.send", "action.status", "control.release"));
  private boolean late;
  private boolean denied;

  private VrliteClient connect() throws IOException {
    var responses = new PipedWriter();
    var input = new BufferedReader(new PipedReader(responses));
    var output = new BufferedWriter(new StringWriter() {
      @Override public void flush() {
        var request = parse(toString());
        getBuffer().setLength(0);
        requests.add(request);
        String method = request.path("method").asText();
        int id = request.path("id").asInt();
        if (!method.equals("api.describe"))
          assertEquals("s1", request.at("/params/session").asText());
        var result = switch (method) {
          case "api.describe" -> obj("version", "1", "session", "s1", "methods", methods);
          case "world.snapshot" -> obj("cursor", "c42");
          case "control.acquire" -> obj("control", "test-token", "expires_in_ms", 15000);
          case "control.release" -> obj("released", true);
          case "chat.send", "prop.grab" -> obj("action_id", "a", "status", "submitted");
          case "action.status" -> obj("action_id", "a", "status", "confirmed");
          default -> throw new AssertionError(method);
        };
        if (late && method.equals("chat.send")) return;
        try {
          if (late && method.equals("action.status"))
            responses.write(str(obj("jsonrpc", "2.0", "id", id - 1, "result", obj())) + "\n");
          var reply = obj("jsonrpc", "2.0", "id", id);
          if (denied && method.equals("prop.grab")) reply.set("error", obj("code", -32001));
          else reply.set("result", result);
          responses.write(str(reply) + "\n");
          responses.flush();
        } catch (IOException e) {
          throw new UncheckedIOException(e);
        }
      }
    });
    return new VrliteClient(input, output, 500);
  }

  private List<String> calls() {
    return requests.stream().map(r -> r.path("method").asText()).toList();
  }

  @Test void grabFollowsDraft() throws IOException {
    try (var client = connect()) {
      assertEquals("c42", client.snapshot().path("cursor").asText());
      assertEquals("confirmed", client.grab("a", "box-1").path("status").asText());
      assertEquals(List.of("api.describe", "world.snapshot", "control.acquire", "prop.grab",
          "action.status", "control.release"), calls());
      assertEquals(obj("session", "s1", "control", "test-token", "action_id", "a",
          "prop", "box-1", "target_face", "near"), requests.get(3).path("params"));
      assertFalse(requests.get(4).path("params").has("control"));
    }
  }

  @Test void readOnlyCannotAcquire() throws IOException {
    methods.remove("prop.grab");
    try (var client = connect()) {
      assertThrows(IOException.class, () -> client.grab("a", "box-1"));
      assertEquals(List.of("api.describe"), calls());
    }
  }

  @Test void timeoutReconcilesOnce() throws IOException {
    late = true;
    try (var client = connect()) {
      var result = client.chat("a", "你好");
      assertEquals("confirmed", result.path("status").asText());
      assertEquals(List.of("api.describe", "control.acquire", "chat.send", "action.status",
          "world.snapshot", "control.release"), calls());
      assertEquals("a", requests.get(3).at("/params/action_id").asText());
    }
  }

  @Test void rejectionReleasesAndBlocksWrites() throws IOException {
    denied = true;
    try (var client = connect()) {
      assertThrows(IOException.class, () -> client.grab("a", "box-1"));
      assertThrows(IOException.class, () -> client.chat("b", "test"));
      assertEquals(List.of("api.describe", "control.acquire", "prop.grab", "control.release"), calls());
    }
  }

  @Test void actorKeepsTextAsOneArgument() {
    var args = Vrlite.actorCommand(Map.of("actor", "actor.exe", "identity-dir", "ai identity",
        "chat", "你好 --grab x"), "invite");
    assertEquals("你好 --grab x", args.getLast());
    assertFalse(args.contains("--grab"));
    assertEquals("invite", args.get(args.indexOf("--invite") + 1));
    assertThrows(IllegalArgumentException.class,
        () -> Vrlite.run(Map.of("actor", "actor.exe", "bridge", "bridge.exe", "identity-dir", "x")));
  }

  @Test void actorRequiresProofAndOmitsChatContent() throws IOException {
    String events = """
        {"event":"chat","text":"private"}
        {"event":"left"}
        {"event":"summary","ok":true,"transport":"quic","self_poses":12,"chat_verified":true,"grab_verified":false}
        """;
    var report = Vrlite.actorReport(new BufferedReader(new StringReader(events)), false);
    assertEquals(12, report.path("self_poses").asInt());
    assertFalse(report.toString().contains("private"));
    assertThrows(IOException.class,
        () -> Vrlite.actorReport(new BufferedReader(new StringReader(events)), true));
    assertThrows(IOException.class,
        () -> Vrlite.actorReport(new BufferedReader(new StringReader("")), false));
  }
}
