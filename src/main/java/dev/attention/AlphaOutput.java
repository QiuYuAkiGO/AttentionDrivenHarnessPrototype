package dev.attention;

import java.io.PrintWriter;
import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/** 单独按序刷新 JSONL。宿主失联时停止会话，避免无限堆积回执或永久占用账本。 */
final class AlphaOutput implements AutoCloseable {
  private record Line(String text) {}
  private static final Line END = new Line(null);
  private final ArrayBlockingQueue<Line> lines = new ArrayBlockingQueue<>(256);
  private final Thread writer;
  private final long timeoutNanos;
  private volatile long started;
  private volatile boolean failed;

  AlphaOutput(PrintWriter sink, Duration timeout) {
    timeoutNanos = timeout.toNanos();
    // 写系统管道不一定能被中断，不能让残留写线程阻止 CLI 退出。
    writer = Thread.ofPlatform().daemon().name("alpha-stdout").start(() -> {
      try {
        while (true) {
          Line line = lines.take();
          if (line == END) return;
          started = System.nanoTime();
          sink.println(line.text());
          if (sink.checkError()) {
            failed = true;
            return;
          }
          started = 0;
        }
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
      } finally {
        if (started != 0) failed = true;
      }
    });
  }

  void check() {
    long since = started;
    if (failed || (since != 0 && System.nanoTime() - since >= timeoutNanos))
      throw unavailable();
  }

  void send(String line) throws InterruptedException {
    enqueue(new Line(line));
  }

  private void enqueue(Line line) throws InterruptedException {
    check();
    if (!lines.offer(line, 100, TimeUnit.MILLISECONDS)) {
      failed = true;
      throw unavailable();
    }
  }

  private static AlphaSession.Fatal unavailable() {
    return new AlphaSession.Fatal("OUTPUT_UNAVAILABLE", "stdout");
  }

  @Override public void close() {
    try {
      enqueue(END);
      if (!writer.join(Duration.ofNanos(timeoutNanos)) || failed) throw unavailable();
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      var failure = unavailable();
      failure.initCause(interrupted);
      throw failure;
    } finally {
      writer.interrupt();
    }
  }
}
