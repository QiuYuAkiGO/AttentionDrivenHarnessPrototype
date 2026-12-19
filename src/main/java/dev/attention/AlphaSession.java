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
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;

/** Alpha 会话进程，协调命令行输入、本地入账和 Memory 回执对账。 */
final class AlphaSession {
  private static final Pattern EVENT_ID = Pattern.compile("(?:msg|cmd):[0-9a-f]{64}");
  private static final Set<String> STATUS_FIELDS = Set.of("op", "event_id");
  private static final String CONFLICT = "EVENT_ID_CONTENT_CONFLICT";
  private static final Input EOF = new Input(null, null, 0);
  /** 标准输入队列的一项，表示已解码的行、读取失败或控制标记。 */
  private record Input(JsonNode frame, IOException failure, long receivedNanos) {
    boolean query() {
      if (frame == null) return false;
      return switch (frame.path("op").asText()) {
        case "status", "progress", "wiki_status" -> true;
        default -> false;
      };
    }
  }

  /** 有界输入队列，协调完整帧入队与空闲超时检查的时序。 */
  static final class InputQueue {
    private final ArrayBlockingQueue<Input> queue = new ArrayBlockingQueue<>(32);
    private Input pending;

    /** 先在与超时检查共用的时序边界标记接收，再等待队列空间。 */
    void put(String line, IOException failure) throws InterruptedException {
      long received;
      synchronized (this) {
        received = System.nanoTime();
        pending = new Input(null, failure, received);
      }
      Input input = new Input(parseFrame(line), failure, received);
      synchronized (this) { pending = input; }
      queue.put(input);
      synchronized (this) {
        pending = null;
      }
    }

    /** 由唯一账本线程按到达顺序取帧，最多等待一轮定时检查。 */
    Input poll() throws InterruptedException { return queue.poll(100, TimeUnit.MILLISECONDS); }

    /** 密集查询不能一直占用账本线程。尚未解析的帧、控制和回执仍优先。 */
    synchronized boolean yieldToInput(boolean allowQueries) {
      if (!allowQueries) return pending != null || !queue.isEmpty();
      if (pending != null && !pending.query()) return true;
      for (var frame : queue) if (!frame.query()) return true;
      return false;
    }

    /** 返回当前无等待帧的时刻，或任一尚未处理帧的最早接收时刻。 */
    synchronized long idleCutoff() {
      var head = queue.peek();
      if (head != null && head != EOF) return head.receivedNanos();
      return pending == null ? System.nanoTime() : pending.receivedNanos();
    }

    /** 排入流结束标志，使先前接收的帧仍按顺序处理。 */
    void close() throws InterruptedException { queue.put(EOF); }
  }

  /** 终止 Alpha 进程的契约错误，保存可公开的错误码和字段。 */
  static final class Fatal extends RuntimeException {
    @java.io.Serial private static final long serialVersionUID = 1L;
    final String code;
    /** 创建带错误码和失败字段的终止错误。 */
    Fatal(String code, String field) {
      super(field);
      this.code = code;
    }
  }

  private final AlphaConfig config;
  private final AlphaLedger ledger;
  private final AlphaMemory memory;
  private final AlphaLedger.Binding binding;
  private final AlphaForeground foreground;
  private final AlphaDreaming dreaming;
  private boolean needsHandshake;

  /** 核对 Memory 与本地身份绑定，再恢复本地待写项的对账资格。 */
  private AlphaSession(AlphaConfig config, AlphaLedger ledger, AlphaMemory memory, AlphaModel model)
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
    foreground = new AlphaForeground(config, ledger, memory, new AlphaLedger.Binding(
        binding.character(), binding.source(), binding.account(), binding.stream(), health.head()), model);
    dreaming = new AlphaDreaming(config, ledger, memory, model, binding.stream());
    dreaming.recover();
    foreground.noteChange(health.head());
  }

  /**
   * 验证配置、获取目录锁并运行 Alpha 会话服务。
   * @param args 完整的 Alpha 命令行参数
   * @return 正常退出时为 0，启动或运行发生契约级终止错误时为 1
   */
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
             var memory = new AlphaMemory(config);
             var model = new AlphaModel(config)) {
          var session = new AlphaSession(config, ledger, memory, model);
          try (session.foreground) {
            session.serve();
          }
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

  /** 输出就绪事件，按行分发请求，并在输入之间推进待写项的对账。 */
  private void serve() throws SQLException, InterruptedException {
    try (var stdout = new AlphaOutput(new PrintWriter(System.out, false, UTF_8), Duration.ofSeconds(10))) {
      stdout.send(Json.str(Json.obj("type", "ready", "character_id", binding.character(),
          "stream_id", binding.stream())));
      serve(stdout);
    }
  }

  private void serve(AlphaOutput stdout) throws SQLException, InterruptedException {
    // 输入可能长时间空闲。账本和投递仍由同一个线程推进，避免同键并发写入。
    var queue = new InputQueue();
    Thread reader = Thread.startVirtualThread(() -> readInput(queue));
    int queries = 0;
    try {
      while (true) {
        Input input = queue.poll();
        stdout.check();
        if (input == EOF) return;
        if (input != null) {
          if (input.failure() != null) throw new Fatal("INVALID_INPUT", "stdin");
          foreground.expireSends(input.receivedNanos());
          stdout.send(Json.str(handle(input.frame())));
          queries = input.query() ? queries + 1 : 0;
        } else {
          // 优先按已收帧的时间结算，避免定时检查抢过队列里的有效回执。
          foreground.expireSends(queue.idleCutoff());
        }
        boolean allowQueries = queries >= 16;
        if (queue.yieldToInput(allowQueries)) continue;
        var entry = ledger.nextPending(config);
        if (entry != null) reconcile(entry);
        if (queue.yieldToInput(allowQueries)) continue;
        queries = 0;
        foreground.tick(dreaming);
        dreaming.tick(foreground.idle());
      }
    } finally {
      reader.interrupt();
    }
  }

  /** 从标准输入读取完整行并排队，使输入等待与账本处理独立。 */
  private static void readInput(InputQueue queue) {
    var stdin = new BufferedInputStream(System.in);
    var line = new ByteArrayOutputStream();
    try {
      try {
        int next;
        while ((next = stdin.read()) != -1) {
          if (next == '\n') {
            queue.put(decode(line), null);
            line.reset();
          } else {
            line.write(next);
          }
        }
        if (line.size() > 0) queue.put(decode(line), null);
      } catch (IOException e) {
        queue.put(null, e);
        return;
      }
      queue.close();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** 解码单行 UTF-8 字节，保留损坏帧以便给该行返回校验错误。 */
  private static String decode(ByteArrayOutputStream line) {
    try {
      return UTF_8.newDecoder().decode(ByteBuffer.wrap(line.toByteArray())).toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /** 只解析一次，调度判定和业务分发使用同一个严格解析结果。 */
  private static JsonNode parseFrame(String line) {
    if (line == null) return null;
    try {
      return Json.M.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readTree(line);
    } catch (IOException e) {
      return null;
    }
  }

  private JsonNode handle(JsonNode frame) throws SQLException, InterruptedException {
    if (frame == null || !frame.isObject()) return invalid("frame");
    try {
      return switch (AlphaEvent.text(frame, "op")) {
        case "receive" -> receive(frame);
        case "status" -> status(frame);
        case "progress" -> foreground.progress(frame);
        case "next_send" -> foreground.nextSend(frame);
        case "send_result" -> foreground.sendResult(frame);
        case "grant", "revoke", "correct" -> control(frame, AlphaEvent.text(frame, "op"));
        case "wiki_status" -> dreaming.status(frame);
        default -> invalid("op");
      };
    } catch (AlphaEvent.InvalidInput e) {
      return invalid(e.getMessage());
    }
  }

  /** 处理白名单内的原消息，冻结首次请求并返回其当前入账状态。 */
  private JsonNode receive(JsonNode frame) throws SQLException, InterruptedException {
    var event = AlphaEvent.admit(frame, config);
    if (event == null) return Json.obj("type", "ignored", "code", "OUT_OF_SCOPE");
    String key = event.key(event.messageId());
    var attention = AlphaAttention.parse(frame, event, ledger);
    var existing = ledger.find(key);
    if (existing != null) {
      if (existing.matches(event, event.ingest(config, null))
          && foreground.store.task(key).attention().equals(attention)) return existing.result("receive");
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
    // 先提交原始身份、冻结请求与受众入站行，进程在 HTTP 调用前后中断都能恢复对账。
    ledger.insert(key, event, event.ingest(config, reference), attention,
        () -> dreaming.onMessageAccepted(event, key));
    foreground.preempt();
    dreaming.preempt();
    post(ledger.find(key));
    return ledger.find(key).result("receive");
  }

  /** 受理并对账认证信封内的控制命令，同键保留原操作和载荷。 */
  private JsonNode control(JsonNode frame, String operation) throws SQLException, InterruptedException {
    var control = AlphaControl.admit(frame, config, operation);
    if (control == null) return Json.obj("type", "ignored", "code", "OUT_OF_SCOPE");
    String key = control.key();
    var entry = ledger.find(key);
    if (entry != null) {
      if (entry.path().equals(control.path()) && AlphaLedger.persistedCommand(entry.request()).equals(control.request())
          && ledger.matchesControlTime(control))
        return entry.result(operation);
      ledger.markConflict(key);
      return result(operation, key, "CONFLICT").put("code", CONFLICT);
    }
    ledger.insert(control, () -> {
      if (control.refusal() == null) dreaming.onControlAccepted(control);
    });
    if (control.refusal() == null) {
      dreaming.preempt();
      if (!operation.equals("grant")) foreground.invalidate();
      post(ledger.find(key));
    }
    return ledger.find(key).result(operation);
  }

  /** 只读查询事件状态，并对已移出白名单的会话隐藏其历史状态。 */
  private JsonNode status(JsonNode frame) throws SQLException {
    AlphaEvent.validateFields(frame, STATUS_FIELDS);
    String key = AlphaEvent.matching(frame, "event_id", EVENT_ID);
    var entry = ledger.find(key);
    // 缩小白名单后，即使账本保留旧事件，也不向调用者暴露它的状态。
    if (entry == null || !config.allows(entry.chatType(), entry.chatId()))
      return result("status", key, "NOT_FOUND");
    return entry.result("status");
  }

  /** 尝试发送已落账的原文，原子保存明确结果或安排下一次对账。 */
  private void post(AlphaLedger.Entry entry) throws SQLException, InterruptedException {
    if (needsHandshake && !verifyMemory(entry)) return;
    if (!entry.sent()) ledger.markSent(entry.key());
    var response = memory.ingest(entry);
    var receipt = memory.receipt(entry, response);
    if (receipt != null) {
      complete(entry, receipt);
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

  /** 校验当前流并先查询回执，再根据查得结果补记或提交原冻结命令。 */
  private void reconcile(AlphaLedger.Entry entry) throws SQLException, InterruptedException {
    if (!verifyMemory(entry)) return;
    var response = memory.lookup(entry.key());
    var receipt = memory.receipt(entry, response);
    if (receipt != null) {
      // 绑定前的回执不能证明正文一致，交回同一路径让 Memory 判定重放。
      if (entry.sent() && receipt.path("seq").longValue() > binding.head())
        complete(entry, receipt);
      else post(entry);
    } else if (response.status() == 200 && response.body().path("status").asText().equals("NOT_FOUND")) {
      // 只有协议明确返回查无回执才可重投，HTTP 404 或查询失败仍保持待写。
      post(entry);
    } else {
      needsHandshake = response.status() == 0 || response.status() >= 500;
      ledger.defer(entry);
    }
  }

  /** 确认持久回执，并把权限与修订的水位传给后续前台读取。 */
  private void complete(AlphaLedger.Entry entry, ObjectNode receipt) throws SQLException {
    ledger.complete(entry.key(), "DURABLE", receipt,
        () -> { dreaming.onDurable(ledger.find(entry.key())); foreground.durable(entry.key()); });
    if (entry.key().startsWith("cmd:")) foreground.noteChange(receipt.path("seq").longValue());
  }

  /**
   * 在对账或连接恢复时重新核验 Memory 身份。
   * @return 握手通过时为真，暂时不可用且已安排下次对账时为假
   */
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

  /** 创建含操作名、事件键和状态的 CLI 结果骨架。 */
  static ObjectNode result(String op, String key, String state) {
    return Json.obj("type", "result", "op", op, "event_id", key, "state", state);
  }

  /** 为当前输入帧返回结构化字段校验错误。 */
  private static ObjectNode invalid(String field) {
    return Json.obj("type", "error", "code", "INVALID_INPUT", "field", field);
  }
}
