package dev.attention;

import static dev.attention.Json.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class VrliteBodyTest {
  private static ObjectNode wave() throws IOException {
    return (ObjectNode) AlphaMcpSession.parse(Files.readString(Path.of("tools/ardy/wave.json")));
  }

  @Test void modelOnlySeesBodyAndCanCorrectAnInvalidCall() throws Exception {
    var requests = new ArrayList<ObjectNode>();
    var attempts = new AtomicInteger();
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/chat", exchange -> {
      var request = (ObjectNode) parse(new String(exchange.getRequestBody().readAllBytes(), UTF_8));
      requests.add(request);
      int i = attempts.incrementAndGet();
      var plan = wave();
      if (i == 1) plan.put("root", 1);
      var call = obj("id", "action-" + i, "type", "function",
          "function", obj("name", "ardy_motion", "arguments", str(plan)));
      var message = obj("role", "assistant", "content", "", "tool_calls",
          i == 2 ? List.of(call, call) : List.of(call));
      byte[] bytes = str(obj("choices", List.of(obj("finish_reason", "tool_calls",
          "message", message)))).getBytes(UTF_8);
      exchange.sendResponseHeaders(200, bytes.length);
      try (var output = exchange.getResponseBody()) { output.write(bytes); }
    });
    server.start();
    try {
      var endpoint = new Config.Endpoint(URI.create("http://127.0.0.1:" + server.getAddress().getPort()
          + "/chat"), "test", "local-secret");
      assertEquals(wave(), BodyPlan.fromModel(endpoint, "挥挥右手"));
      assertEquals(3, attempts.get());
      for (var request : requests) {
        assertEquals(1, request.get("tools").size());
        assertEquals("ardy_motion", request.at("/tools/0/function/name").asText());
        assertFalse(request.get("parallel_tool_calls").booleanValue());
        assertEquals(obj("instruction", "挥挥右手"), parse(request.at("/messages/1/content").asText()));
        assertFalse(str(request).contains("local-secret"));
      }
    } finally {
      server.stop(0);
    }
  }

  @Test void rejectsOutOfBoundsTargetsAndUndeclaredFields() throws Exception {
    assertNull(BodyPlan.violation(wave()));
    assertEquals(90, BodyPlan.frameCount(wave()));
    assertNotNull(BodyPlan.violation(wave().put("control", "fake")));
    assertNotNull(BodyPlan.violation(wave().put("duration_ms", 6001)));
    assertNotNull(BodyPlan.violation(wave().put("duration_ms", "3000")));
    assertNotNull(BodyPlan.violation(wave().put("duration_ms", 2000)));
    assertNotNull(BodyPlan.violation(wave().put("forward_mm", 3000).put("right_mm", 1)));
    var plan = wave();
    var wrist = (ObjectNode) plan.at("/targets/1");
    wrist.put("joint", "owner");
    assertNotNull(BodyPlan.violation(plan));
    wrist.put("joint", "right_hand").put("at_ms", 701);
    assertNotNull(BodyPlan.violation(plan));
    wrist.put("at_ms", 1000).put("up_mm", 2200);
    assertNotNull(BodyPlan.violation(plan));
    plan = wave();
    ((ObjectNode)plan.at("/look/0")).put("pitch_deg", 99);
    assertNotNull(BodyPlan.violation(plan));
    assertThrows(IOException.class, () -> AlphaMcpSession.parse("{\"key\":1,\"key\":2}"));
  }

  @Test void cannotMixActorBridgeAndBodyModes() {
    assertThrows(IllegalArgumentException.class, () -> Vrlite.run(Map.of("actor","x","body","hello")));
    assertThrows(IllegalArgumentException.class, () -> Vrlite.run(Map.of("bridge","x","body-plan","y")));
    assertThrows(IllegalArgumentException.class, () -> Vrlite.run(Map.of("body","x","body-plan","y")));
    assertThrows(IllegalArgumentException.class, () -> Vrlite.run(Map.of("body","x","body-actor","y")));
    assertThrows(IllegalArgumentException.class, () -> Vrlite.run(Map.of("body-plan","x","config","y")));
  }

  @Test void checksAllFramesBeforeSendingOnlyTheTrackers() throws Exception {
    var point = List.of(0, 0, 0);
    var rotation = List.of(0, 0, 0, 1);
    var frame = obj("root_mm", point, "yaw_rad", 0, "trackers_mm", Collections.nCopies(3, point),
        "rotations_xyzw", Collections.nCopies(3, rotation), "joints_mm", Collections.nCopies(30, point));
    var clip = obj("model", VrliteBody.MODEL, "fps", 30, "joints", Collections.nCopies(30,"body"),
        "parents", Collections.nCopies(30, 0), "frames", Collections.nCopies(90,frame));
    var wire = VrliteBody.validateClip(clip, wave());
    assertEquals(90, wire.size());
    assertFalse(wire.getLast().has("joints_mm"));
    var last = (ObjectNode)clip.at("/frames/89");
    last.put("yaw_rad", 1);
    assertThrows(IOException.class, () -> VrliteBody.validateClip(clip, wave()));
    last.put("yaw_rad", 0).putArray("root_mm").add(20).add(0).add(0);
    assertThrows(IOException.class, () -> VrliteBody.validateClip(clip, wave()));
    last.set("root_mm", frame.get("root_mm"));
    last.set("rotations_xyzw", M.valueToTree(Collections.nCopies(3, List.of(0,0,0,0))));
    assertThrows(IOException.class, () -> VrliteBody.validateClip(clip, wave()));
  }

  @Test void finalEchoAndLeaveAreRequiredAndRoomDataIsNotLogged() throws IOException {
    var report = obj("transport","quic","sent",90,"matched",86,"root_corrections",2,
        "final_echo",true,"left",true,"invite","room-secret");
    assertFalse(str(VrliteBody.receipt(report, 90)).contains("room-secret"));
    assertThrows(IOException.class, () -> VrliteBody.receipt(report.put("final_echo",false), 90));
    report.put("final_echo",true);
    assertThrows(IOException.class, () -> VrliteBody.receipt(report.put("left",false), 90));
    report.put("left",true);
    assertThrows(IOException.class, () -> VrliteBody.receipt(report.put("matched",91), 90));
  }
}
