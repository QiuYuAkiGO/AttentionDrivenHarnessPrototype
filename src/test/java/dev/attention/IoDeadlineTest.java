package dev.attention;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(12)
class IoDeadlineTest {
  @Test void sustainedPollingYieldsToTimersButNeverOvertakesControlOrReceipts() throws Exception {
    for (String op : new String[]{"revoke", "correct", "receive", "send_result", "next_send"}) {
      var input = new AlphaSession.InputQueue();
      for (int i = 0; i < 20; i++) input.put(Json.str(Json.obj("op", "progress")), null);
      assertTrue(input.yieldToInput(false));
      assertFalse(input.yieldToInput(true));
      input.put(Json.str(Json.obj("op", op)), null);
      input.put(Json.str(Json.obj("op", "status")), null);
      assertTrue(input.yieldToInput(true), op);
    }
  }

  @Test void serialStudioCanProcessAnotherPostWhileReading(@TempDir Path dir) throws Exception {
    var cfg = new Config("mock", null, null, 0, "serial", 30_000);
    try (var studio = new Studio(cfg, dir, 0);
         var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
      studio.start();
      var uri = URI.create("http://127.0.0.1:" + studio.port() + "/api/runs");
      try (var first = new Socket("127.0.0.1", studio.port())) {
        first.setSoTimeout(3000);
        var in = new BufferedReader(new InputStreamReader(first.getInputStream(), StandardCharsets.US_ASCII));
        var out = first.getOutputStream();
        // 等服务端同意接收正文，留一个字节在第二次请求返回后再发送。
        out.write(("POST /api/runs HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: 2\r\n"
            + "Expect: 100-continue\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        assertTrue(in.readLine().contains("100"));
        while (!in.readLine().isEmpty()) {}
        out.write('{');
        var other = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3))
            .POST(HttpRequest.BodyPublishers.ofString("{}")).build();
        assertEquals(201, client.send(other, HttpResponse.BodyHandlers.ofString()).statusCode());
        out.write('}');
        assertTrue(in.readLine().contains("201"));
      }
    }
  }

  @Test void modelDeadlineCoversPartialBodyAndReleasesSlot() throws Exception {
    var firstByte = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 4);
    try (var handlers = Executors.newVirtualThreadPerTaskExecutor()) {
      server.setExecutor(handlers);
      server.createContext("/", exchange -> {
        try (exchange) {
          exchange.getRequestBody().readAllBytes();
          exchange.sendResponseHeaders(200, 2);
          var out = exchange.getResponseBody();
          out.write('{');
          out.flush();
          if (firstByte.getCount() > 0) {
            firstByte.countDown();
            try { finish.await(6, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
          }
          out.write('}');
        }
      });
      server.start();
      var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
      try (var model = new AlphaModel(new Config.Endpoint(uri, "local", "test"))) {
        var call = model.submit(() -> model.toolRequest(Json.obj(), 1500));
        assertTrue(firstByte.await(3, TimeUnit.SECONDS));
        assertEquals(408, call.get(3, TimeUnit.SECONDS).status());
        assertEquals(200, model.toolRequest(Json.obj(), 2000).status());
      } finally {
        finish.countDown();
        server.stop(0);
      }
    }
  }

  @Test void outputDrainsInOrderAndReportsBrokenSink() throws Exception {
    var text = new StringWriter();
    try (var out = new AlphaOutput(new PrintWriter(text), Duration.ofSeconds(2))) {
      out.send("first");
      out.send("second");
    }
    assertEquals(java.util.List.of("first", "second"), text.toString().lines().toList());
    var sink = new PrintWriter(OutputStream.nullOutputStream());
    sink.close();
    var failure = assertThrows(AlphaSession.Fatal.class, () -> {
      try (var out = new AlphaOutput(sink, Duration.ofSeconds(1))) { out.send("reply"); }
    });
    assertEquals("OUTPUT_UNAVAILABLE", failure.code);
  }

  @Test void stalledOutputDoesNotTrapTheLedgerThread() throws Exception {
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var sink = new PrintWriter(new StringWriter() {
      @Override public void flush() {
        entered.countDown();
        try { release.await(5, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
      }
    });
    var out = new AlphaOutput(sink, Duration.ofMillis(500));
    try {
      out.send("one");
      assertTrue(entered.await(1, TimeUnit.SECONDS));
      out.send("two");
      assertThrows(AlphaSession.Fatal.class, out::close);
    } finally {
      release.countDown();
    }
  }

  @Test void interruptedDrainPreservesCancellationAndReportsUndeliveredOutput() throws Exception {
    var task = new FutureTask<>(() -> {
      var output = new AlphaOutput(new PrintWriter(new StringWriter()), Duration.ofSeconds(1));
      Thread.currentThread().interrupt();
      var failure = assertThrows(AlphaSession.Fatal.class, output::close);
      assertEquals("OUTPUT_UNAVAILABLE", failure.code);
      assertInstanceOf(InterruptedException.class, failure.getCause());
      return Thread.currentThread().isInterrupted();
    });
    Thread.startVirtualThread(task);
    assertTrue(task.get(3, TimeUnit.SECONDS));
  }

  @Test void bridgeWriteTimeoutDisablesConnection() throws Exception {
    var responses = new PipedWriter();
    var input = new BufferedReader(new PipedReader(responses));
    var stalled = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var output = new BufferedWriter(new StringWriter()) {
      int writes;
      @Override public void flush() throws IOException {
        if (++writes == 1) {
          responses.write("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"version\":\"1\","
              + "\"session\":\"s\",\"methods\":[\"world.snapshot\"]}}\n");
          responses.flush();
        } else {
          stalled.countDown();
          try { release.await(6, TimeUnit.SECONDS); }
          catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
      }
    };
    try (responses; var client = new VrliteClient(input, output, 500)) {
      var error = assertThrows(IOException.class, client::snapshot);
      assertEquals(0, stalled.getCount());
      assertInstanceOf(TimeoutException.class, error.getCause());
      assertThrows(EOFException.class, client::snapshot);
    } finally {
      release.countDown();
    }
  }
}
