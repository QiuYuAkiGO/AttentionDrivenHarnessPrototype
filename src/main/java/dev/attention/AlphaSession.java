package dev.attention;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

final class AlphaSession {
  private static final Pattern EVENT_ID = Pattern.compile("msg:[0-9a-f]{64}");
  private static final Set<String> STATUS_FIELDS = Set.of("op", "event_id");
  private static final String CONFLICT = "EVENT_ID_CONTENT_CONFLICT";
  private static final Input EOF = new Input(null, null);
  private record Input(String line, IOException failure) {}

  static final class Fatal extends RuntimeException {
    final String code;
    Fatal(String code, String field) {
      super(field);
      this.code = code;
    }
  }

  private final AlphaConfig config;
  private final AlphaLedger ledger;
  private final AlphaMemory memory;
  private final AlphaLedger.Binding binding;
  private boolean needsHandshake;

  private AlphaSession(AlphaConfig config, AlphaLedger ledger, AlphaMemory memory)
      throws SQLException, InterruptedException {
    this.config = config;
    this.ledger = ledger;
    this.memory = memory;
    var existing = ledger.binding();
    if (existing != null) existing.checkConfig(config);
    var health = memory.health();
    if (existing == null) {
      binding = new AlphaLedger.Binding(config.character(), config.source(), config.account(),
          health.stream(), health.head());
      ledger.bind(binding);
    } else {
      existing.checkStream(health.stream());
      binding = existing;
    }
    ledger.resetPendingSchedule();
  }

  static int run(String[] args) throws InterruptedException {
    var stderr = new PrintWriter(System.err, true, UTF_8);
    try {
      var config = AlphaConfig.load(args);
      Files.createDirectories(config.directory());
      // 目录锁覆盖握手、恢复与运行期，防止第二个写进程接管同一写入源的账本。
      try (var file = FileChannel.open(config.directory().resolve("alpha.lock"),
               StandardOpenOption.WRITE, StandardOpenOption.CREATE);
           var lock = file.tryLock()) {
        if (lock == null) throw new Fatal("LOCAL_STORAGE_UNAVAILABLE", "dataDirectory");
        try (var ledger = AlphaLedger.open(config.directory());
             var memory = new AlphaMemory(config)) {
          new AlphaSession(config, ledger, memory).serve();
        }
      }
      return 0;
    } catch (Fatal failure) {
      stderr.println(Json.str(Json.obj("type", "fatal", "code", failure.code, "field", failure.getMessage())));
    } catch (IOException | SQLException | SecurityException failure) {
      stderr.println(Json.str(Json.obj("type", "fatal", "code", "LOCAL_STORAGE_UNAVAILABLE",
          "field", "dataDirectory")));
    }
    return 1;
  }

  private void serve() throws SQLException, InterruptedException {
    var stdout = new PrintWriter(System.out, true, UTF_8);
    stdout.println(Json.str(Json.obj("type", "ready", "character_id", binding.character(),
        "stream_id", binding.stream())));
    // 输入可能长时间空闲。账本和投递仍由同一个线程推进，避免同键并发写入。
    var queue = new ArrayBlockingQueue<Input>(32);
    Thread reader = Thread.startVirtualThread(() -> readInput(queue));
    try {
      while (true) {
        Input input = queue.poll(100, TimeUnit.MILLISECONDS);
        if (input == EOF) return;
        if (input != null) {
          if (input.failure() != null) throw new Fatal("INVALID_INPUT", "stdin");
          JsonNode response = input.line() == null ? invalid("frame") : handle(input.line());
          stdout.println(Json.str(response));
        }
        var entry = ledger.nextPending(config);
        if (entry != null) reconcile(entry);
      }
    } finally {
      reader.interrupt();
    }
  }

  private static void readInput(ArrayBlockingQueue<Input> queue) {
    var stdin = new BufferedInputStream(System.in);
    var line = new ByteArrayOutputStream();
    try {
      try {
        int next;
        while ((next = stdin.read()) != -1) {
          if (next == '\n') {
            queue.put(decode(line));
            line.reset();
          } else {
            line.write(next);
          }
        }
        if (line.size() > 0) queue.put(decode(line));
      } catch (IOException e) {
        queue.put(new Input(null, e));
        return;
      }
      queue.put(EOF);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private static Input decode(ByteArrayOutputStream line) {
    try {
      String text = UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString();
      return new Input(text, null);
    } catch (CharacterCodingException e) {
      return new Input(null, null);
    }
  }

  private JsonNode handle(String line) throws SQLException, InterruptedException {
    JsonNode frame;
    try {
      frame = Json.M.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(line);
    } catch (IOException e) {
      return invalid("frame");
    }
    if (frame == null || !frame.isObject()) return invalid("frame");
    try {
      return switch (AlphaEvent.text(frame, "op")) {
        case "receive" -> receive(frame);
        case "status" -> status(frame);
        default -> invalid("op");
      };
    } catch (AlphaEvent.InvalidInput e) {
      return invalid(e.getMessage());
    }
  }

  private JsonNode receive(JsonNode frame) throws SQLException, InterruptedException {
    var event = AlphaEvent.admit(frame, config);
    if (event == null) return Json.obj("type", "ignored", "code", "OUT_OF_SCOPE");
    String key = event.key(event.messageId());
    var existing = ledger.find(key);
    if (existing != null) {
      if (existing.matches(event, event.ingest(config, null))) return existing.result("receive");
      ledger.markConflict(key);
      return result("receive", key, "CONFLICT").put("code", CONFLICT);
    }
    JsonNode reference = null;
    if (event.replyId() != null) {
      var reply = ledger.find(event.key(event.replyId()));
      if (reply != null && reply.state().equals("DURABLE"))
        reference = Json.obj("record_id", reply.details().path("record_id"),
            "revision", reply.details().path("revision"));
    }
    ledger.insert(key, event, event.ingest(config, reference));
    post(ledger.find(key));
    return ledger.find(key).result("receive");
  }

  private JsonNode status(JsonNode frame) throws SQLException {
    AlphaEvent.validateFields(frame, STATUS_FIELDS);
    String key = AlphaEvent.matching(frame, "event_id", EVENT_ID);
    var entry = ledger.find(key);
    if (entry == null || !config.allows(entry.chatType(), entry.chatId()))
      return result("status", key, "NOT_FOUND");
    return entry.result("status");
  }

  private void post(AlphaLedger.Entry entry) throws SQLException, InterruptedException {
    if (needsHandshake && !verifyMemory(entry)) return;
    if (!entry.sent()) ledger.markSent(entry.key());
    var response = memory.ingest(entry);
    var receipt = memory.receipt(entry.key(), response);
    if (receipt != null) {
      ledger.complete(entry.key(), "DURABLE", receipt);
    } else if (response.status() == 409 && response.code().equals(CONFLICT)) {
      ledger.complete(entry.key(), "CONFLICT", Json.obj("code", CONFLICT));
    } else if (response.status() >= 400 && response.status() < 500 && !response.code().isEmpty()) {
      var refusal = Json.obj("http_status", response.status(), "code", response.code());
      if (response.body().path("field").isTextual()) refusal.set("field", response.body().path("field"));
      ledger.complete(entry.key(), "REFUSED", refusal);
    } else {
      needsHandshake = response.status() == 0 || response.status() >= 500;
      ledger.defer(entry);
    }
  }

  private void reconcile(AlphaLedger.Entry entry) throws SQLException, InterruptedException {
    if (!verifyMemory(entry)) return;
    var response = memory.lookup(entry.key());
    var receipt = memory.receipt(entry.key(), response);
    if (receipt != null) {
      // 绑定前的回执不能证明正文一致，交回同一路径让 Memory 判定重放。
      if (entry.sent() && receipt.path("seq").longValue() > binding.head())
        ledger.complete(entry.key(), "DURABLE", receipt);
      else post(entry);
    } else if (response.status() == 200 && response.body().path("status").asText().equals("NOT_FOUND")) {
      post(entry);
    } else {
      needsHandshake = response.status() == 0 || response.status() >= 500;
      ledger.defer(entry);
    }
  }

  private boolean verifyMemory(AlphaLedger.Entry entry) throws InterruptedException, SQLException {
    try {
      binding.checkStream(memory.health().stream());
      needsHandshake = false;
      return true;
    } catch (Fatal failure) {
      if (!failure.code.equals("MEMORY_NOT_READY")) throw failure;
      needsHandshake = true;
      ledger.defer(entry);
      return false;
    }
  }

  static ObjectNode result(String op, String key, String state) {
    return Json.obj("type", "result", "op", op, "event_id", key, "state", state);
  }

  private static ObjectNode invalid(String field) {
    return Json.obj("type", "error", "code", "INVALID_INPUT", "field", field);
  }
}
