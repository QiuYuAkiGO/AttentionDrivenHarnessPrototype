package dev.attention.alpha;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 通过官方 CLI 入口启动并驱动 Alpha 进程的黑盒测试夹具。
 *
 * <p>默认使用当前测试类路径调用 {@code dev.attention.Main alpha --config <file>}，
 * 以便 {@code mvn test} 始终验证刚编译的最新字节码；当显式设置系统属性
 * {@code attention.harness.jar} 时，改用 {@code java -jar <jar> alpha --config <file>}。
 */
final class AlphaProcessHarness implements AutoCloseable {

    static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String EOF_SENTINEL = new String("<<EOF>>");

    private final Process process;
    private final BufferedWriter stdin;
    private final BlockingQueue<String> stdoutQueue = new LinkedBlockingQueue<>();
    private final List<String> allStdoutLines = new CopyOnWriteArrayList<>();
    private final List<String> allStderrLines = new CopyOnWriteArrayList<>();
    private final CountDownLatch stdoutDone = new CountDownLatch(1);
    private final CountDownLatch stderrDone = new CountDownLatch(1);
    private boolean stdinClosed;

    private AlphaProcessHarness(Process process) {
        this.process = process;
        this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        startReader("alpha-stdout-reader", process.getInputStream(), allStdoutLines, stdoutQueue, stdoutDone);
        startReader("alpha-stderr-reader", process.getErrorStream(), allStderrLines, null, stderrDone);
    }

    static AlphaProcessHarness start(Path configPath, Path workingDirectory, Map<String, String> envOverrides)
            throws IOException {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String jarOverride = System.getProperty("attention.harness.jar");

        List<String> command = new ArrayList<>();
        command.add(javaBin);
        if (jarOverride != null && !jarOverride.isBlank()) {
            command.add("-jar");
            command.add(jarOverride);
        } else {
            command.add("-cp");
            command.add(System.getProperty("java.class.path"));
            command.add("dev.attention.Main");
        }
        command.add("alpha");
        command.add("--config");
        command.add(configPath.toAbsolutePath().toString());

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(workingDirectory.toFile());
        if (envOverrides != null) {
            pb.environment().putAll(envOverrides);
        }
        return new AlphaProcessHarness(pb.start());
    }

    private static void startReader(
            String threadName,
            java.io.InputStream stream,
            List<String> sink,
            BlockingQueue<String> queue,
            CountDownLatch done) {
        Thread thread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    sink.add(line);
                    if (queue != null) {
                        queue.offer(line);
                    }
                }
            } catch (IOException ignored) {
                // 进程强杀或流关闭后退出读线程，已读内容保存在 sink 中供断言诊断。
            } finally {
                if (queue != null) {
                    queue.offer(EOF_SENTINEL);
                }
                done.countDown();
            }
        }, threadName);
        thread.setDaemon(true);
        thread.start();
    }

    void sendRawLine(String line) throws IOException {
        stdin.write(line);
        stdin.newLine();
        stdin.flush();
    }

    String readStdoutLine(Duration timeout) throws InterruptedException {
        String line = stdoutQueue.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (line == null) {
            throw new AssertionError("等待 Alpha stdout 行超时(" + timeout + ")；当前 stderr:\n" + stderrText());
        }
        if (line == EOF_SENTINEL) {
            return null;
        }
        return line;
    }

    JsonNode readStdoutJson(Duration timeout) throws Exception {
        String line = readStdoutLine(timeout);
        if (line == null) {
            throw new AssertionError("预期从 Alpha stdout 读取 JSON 行，但已到达 EOF；stderr:\n" + stderrText());
        }
        return MAPPER.readTree(line);
    }

    JsonNode sendAndReadJson(String rawLine, Duration timeout) throws Exception {
        sendRawLine(rawLine);
        return readStdoutJson(timeout);
    }

    void closeStdin() throws IOException {
        if (!stdinClosed) {
            stdinClosed = true;
            stdin.close();
        }
    }

    int waitForExit(Duration timeout) throws InterruptedException {
        boolean exited = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (!exited) {
            throw new AssertionError("等待 Alpha 进程退出超时(" + timeout + ")；stdout:\n"
                    + stdoutText() + "\nstderr:\n" + stderrText());
        }
        stdoutDone.await(5, TimeUnit.SECONDS);
        stderrDone.await(5, TimeUnit.SECONDS);
        return process.exitValue();
    }

    List<String> stdoutLines() {
        return List.copyOf(allStdoutLines);
    }

    List<String> stderrLines() {
        return List.copyOf(allStderrLines);
    }

    String stdoutText() {
        return String.join("\n", allStdoutLines);
    }

    String stderrText() {
        return String.join("\n", allStderrLines);
    }

    /**
     * 按契约第 1 节：启动或运行致命失败时，stderr 末行（忽略尾部空行）为 fatal JSON。
     */
    JsonNode lastStderrFatalJson() throws Exception {
        for (int i = allStderrLines.size() - 1; i >= 0; i--) {
            String candidate = allStderrLines.get(i).trim();
            if (!candidate.isEmpty()) {
                return MAPPER.readTree(candidate);
            }
        }
        throw new AssertionError("预期 stderr 末行包含 fatal JSON，但 stderr 为空");
    }

    @Override
    public void close() {
        try {
            closeStdin();
        } catch (IOException ignored) {
        }
        if (process.isAlive()) {
            process.destroy();
            try {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    process.waitFor(3, TimeUnit.SECONDS);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            }
        }
    }
}
