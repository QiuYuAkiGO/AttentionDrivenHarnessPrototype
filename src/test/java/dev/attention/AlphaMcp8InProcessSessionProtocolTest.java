package dev.attention;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code alpha-tools/1} 核心契约 M8：进程内 MCP 通道 {@code dev.attention.AlphaMcpSession} 协议测试。
 *
 * <p>严格按 {@code 02-mcp.md} §1.2 与 §6 核对 {@code open / exchange / close} 签名、
 * MCP {@code 2025-11-25} 握手顺序、未就绪 {@code -32002}、{@code tools/list} 裁剪与描述、
 * {@code tools/call} 单次分派、未知/不可见工具 {@code -32602}、{@code notifications/cancelled}
 * 以及关闭后 {@code IllegalStateException}。
 */
class AlphaMcp8InProcessSessionProtocolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SESSION_CLASS = "dev.attention.AlphaMcpSession";

    /**
     * 通过约定公开签名反射打开 {@code dev.attention.AlphaMcpSession}，确保测试在实现前亦可编译，
     * 并在运行时严格校验契约类、静态工厂与方法签名。
     *
     * @param visibleTools 本分支可见工具集合
     * @param invoke       业务处理器替身（仅用于传输协议验收）
     * @return 包装后的通道句柄
     * @throws Exception 类或方法签名缺失时抛出
     */
    private static SessionHandle openSession(
            Set<String> visibleTools,
            BiFunction<String, ObjectNode, ObjectNode> invoke) throws Exception {
        Class<?> cls = Class.forName(SESSION_CLASS);
        assertTrue(AutoCloseable.class.isAssignableFrom(cls), "AlphaMcpSession 必须实现 AutoCloseable");
        Method open = cls.getDeclaredMethod("open", Set.class, BiFunction.class);
        Method exchange = cls.getDeclaredMethod("exchange", byte[].class);
        assertEquals(Optional.class, exchange.getReturnType(), "exchange 必须返回 Optional<byte[]>");
        Object instance = open.invoke(null, visibleTools, invoke);
        return new SessionHandle((AutoCloseable) instance, exchange);
    }

    private record SessionHandle(AutoCloseable instance, Method exchangeMethod) implements AutoCloseable {

        @SuppressWarnings("unchecked")
        Optional<byte[]> exchange(String json) throws Exception {
            try {
                return (Optional<byte[]>) exchangeMethod.invoke(
                        instance, (Object) json.getBytes(StandardCharsets.UTF_8));
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException re) {
                    throw re;
                }
                if (e.getCause() instanceof Exception ex) {
                    throw ex;
                }
                throw e;
            }
        }

        @Override
        public void close() throws Exception {
            instance.close();
        }
    }

    /**
     * 正例：完成 {@code initialize} → {@code notifications/initialized} 握手后，
     * {@code tools/list} 仅返回当前分支可见工具且附带 {@code description}/{@code inputSchema}/{@code outputSchema}，
     * {@code tools/call} 仅分派一次业务处理器并返回配对 {@code id} 的结构化结果。
     *
     * @throws Exception 协议或反射异常
     */
    @Test
    void handshakeToolsListAndSingleDispatchSucceed() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        BiFunction<String, ObjectNode, ObjectNode> handler = (name, args) -> {
            calls.incrementAndGet();
            assertEquals("reply_current", name);
            assertEquals("周三找小陈报名。", args.path("text").asText());
            ObjectNode result = MAPPER.createObjectNode();
            result.put("isError", false);
            result.putObject("structuredContent").put("state", "QUEUED");
            result.putArray("content").addObject()
                    .put("type", "text")
                    .put("text", "{\"state\":\"QUEUED\"}");
            return result;
        };

        try (SessionHandle session = openSession(Set.of("reply_current", "finish_without_reply"), handler)) {
            Optional<byte[]> initResp = session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
                            + "{\"protocolVersion\":\"2025-11-25\",\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"},\"capabilities\":{}}}");
            assertTrue(initResp.isPresent());
            JsonNode initJson = MAPPER.readTree(initResp.get());
            assertEquals(1, initJson.path("id").asInt());
            assertEquals("2025-11-25", initJson.path("result").path("protocolVersion").asText());
            assertEquals("alpha-tools", initJson.path("result").path("serverInfo").path("name").asText());
            assertEquals("1", initJson.path("result").path("serverInfo").path("version").asText());
            assertFalse(initJson.path("result").path("capabilities").path("tools").path("listChanged").asBoolean(true));

            // 通知无响应。
            Optional<byte[]> initializedResp = session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
            assertTrue(initializedResp.isEmpty(), "notifications/initialized 不得返回响应");

            Optional<byte[]> listResp = session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}");
            assertTrue(listResp.isPresent());
            JsonNode tools = MAPPER.readTree(listResp.get()).path("result").path("tools");
            assertEquals(2, tools.size(), "tools/list 必须严格按 visibleTools 裁剪");
            for (JsonNode t : tools) {
                assertFalse(t.path("description").asText().isBlank());
                assertTrue(t.path("inputSchema").isObject());
                assertTrue(t.path("outputSchema").isObject());
            }

            Optional<byte[]> callResp = session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"id\":17,\"method\":\"tools/call\",\"params\":"
                            + "{\"name\":\"reply_current\",\"arguments\":{\"text\":\"周三找小陈报名。\"}}}");
            assertTrue(callResp.isPresent());
            JsonNode callJson = MAPPER.readTree(callResp.get());
            assertEquals(17, callJson.path("id").asInt());
            assertFalse(callJson.path("result").path("isError").asBoolean(true));
            assertEquals("QUEUED", callJson.path("result").path("structuredContent").path("state").asText());
            assertEquals(1, calls.get(), "合法调用必须且只能分派一次业务处理器");
        }
    }

    /**
     * 反例：未完成握手前调用 {@code tools/list} 或 {@code tools/call} 返回 {@code -32002}；
     * 握手后调用未知或不可见工具返回 {@code -32602}；非法 JSON 返回 {@code -32700}；
     * 重复关闭幂等，关闭后再调用 {@code exchange} 抛出 {@code IllegalStateException}；以上均不调用业务处理器。
     *
     * @throws Exception 协议或反射异常
     */
    @Test
    void rejectsPreHandshakeUnknownToolBadJsonAndClosedExchange() throws Exception {
        AtomicInteger calls = new AtomicInteger(0);
        BiFunction<String, ObjectNode, ObjectNode> handler = (name, args) -> {
            calls.incrementAndGet();
            return MAPPER.createObjectNode();
        };

        SessionHandle session = openSession(Set.of("reply_current"), handler);
        try {
            // 1) 握手前调用 tools/list -> -32002。
            JsonNode preList = MAPPER.readTree(session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}").orElseThrow());
            assertEquals(-32002, preList.path("error").path("code").asInt());

            // 2) 完成握手。
            session.exchange("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":"
                    + "{\"protocolVersion\":\"2025-11-25\",\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"},\"capabilities\":{}}}");
            session.exchange("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

            // 3) 调用本分支不可见的工具（finish_without_reply 不在 visibleTools）-> -32602。
            JsonNode hidden = MAPPER.readTree(session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":"
                            + "{\"name\":\"finish_without_reply\",\"arguments\":{}}}").orElseThrow());
            assertEquals(-32602, hidden.path("error").path("code").asInt());

            // 4) 无法解析的 JSON -> -32700。
            JsonNode badJson = MAPPER.readTree(session.exchange("{not-json").orElseThrow());
            assertEquals(-32700, badJson.path("error").path("code").asInt());

            assertEquals(0, calls.get(), "协议错误与不可见工具绝不得触发业务处理器");
        } finally {
            session.close();
            // 重复 close 必须安全幂等。
            session.close();
        }

        // 关闭后再调用 exchange 必须抛出 IllegalStateException。
        assertThrows(IllegalStateException.class, () ->
                session.exchange("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\",\"params\":{}}"));
        assertEquals(0, calls.get());
    }

    /**
     * 正例：业务处理器阻塞执行期间，通过 {@code notifications/cancelled} 取消该在途请求时，
     * 通道必须能并发接收取消通知并丢弃迟到结果，使原请求返回 {@code Optional.empty()}。
     *
     * @throws Exception 协议或并发异常
     */
    @Test
    void cancellationDropsLateToolResponseAndReturnsEmpty() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BiFunction<String, ObjectNode, ObjectNode> slowHandler = (name, args) -> {
            entered.countDown();
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            ObjectNode result = MAPPER.createObjectNode();
            result.put("isError", false);
            result.putObject("structuredContent").put("state", "QUEUED");
            return result;
        };

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (SessionHandle session = openSession(Set.of("reply_current"), slowHandler)) {
            session.exchange("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":"
                    + "{\"protocolVersion\":\"2025-11-25\",\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"},\"capabilities\":{}}}");
            session.exchange("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

            Future<Optional<byte[]>> inflight = pool.submit(() -> session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"tools/call\",\"params\":"
                            + "{\"name\":\"reply_current\",\"arguments\":{\"text\":\"迟到结果\"}}}"));
            assertTrue(entered.await(5, TimeUnit.SECONDS), "应已进入业务处理器");

            Optional<byte[]> cancelAck = session.exchange(
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":99}}");
            assertTrue(cancelAck.isEmpty(), "取消通知本身不返回响应");
            release.countDown();

            Optional<byte[]> result = inflight.get(5, TimeUnit.SECONDS);
            assertTrue(result.isEmpty(), "已被取消的在途请求迟到结果必须被丢弃并返回 Optional.empty()");
        } finally {
            pool.shutdownNow();
        }
    }
}
