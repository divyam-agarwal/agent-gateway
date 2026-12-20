package dev.agentgateway.downstream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import dev.agentgateway.mockcrm.MockCrmApplication;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class HttpDownstreamTransportTest {
    private static final Duration SECONDS_5 = Duration.ofSeconds(5);
    private static final int ONE_MIB = 1_048_576;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    /** Handles one stub exchange; {@code body} is the already-read request body. */
    interface StubHandler {
        void handle(HttpExchange ex, String body) throws IOException;
    }

    record Recorded(String method, Headers headers, String body) {}

    private final HttpClient client = HttpClient.newBuilder()
            .executor(Executors.newVirtualThreadPerTaskExecutor())
            .connectTimeout(SECONDS_5)
            .build();
    private final List<Recorded> recorded = new CopyOnWriteArrayList<>();
    /** Released in teardown so stub handlers that hang on purpose let the stub stop. */
    private final CountDownLatch release = new CountDownLatch(1);
    private volatile StubHandler handler = HttpDownstreamTransportTest::defaultHandler;
    private HttpServer stub;
    private HttpDownstreamTransport t;

    @BeforeEach void startStub() throws IOException {
        stub = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        stub.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        stub.createContext("/mcp", ex -> {
            try (ex) {
                String body = new String(ex.getRequestBody().readAllBytes(), UTF_8);
                recorded.add(new Recorded(ex.getRequestMethod(), ex.getRequestHeaders(), body));
                handler.handle(ex, body);
            }
        });
        stub.start();
    }

    @AfterEach void tearDown() {
        if (t != null) t.close();
        release.countDown();
        stub.stop(0);
        client.close();
    }

    private URI stubEndpoint() {
        return URI.create("http://127.0.0.1:" + stub.getAddress().getPort() + "/mcp");
    }

    private HttpDownstreamTransport startTransport(URI endpoint) throws IOException {
        t = new HttpDownstreamTransport(endpoint, client, ONE_MIB);
        t.start();
        return t;
    }

    // ---- stub helpers ----------------------------------------------------------------------------

    /** initialize ⇒ JSON result + session header; other requests ⇒ JSON echo of params; notifications/responses ⇒ 202. */
    private static void defaultHandler(HttpExchange ex, String body) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) {
            ex.sendResponseHeaders(200, -1);
            return;
        }
        JsonNode msg = MAPPER.readTree(body);
        if (!msg.has("id") || !msg.has("method")) {
            ex.sendResponseHeaders(202, -1);
            return;
        }
        if ("initialize".equals(msg.get("method").asString())) {
            ex.getResponseHeaders().add("Mcp-Session-Id", "s-123");
        }
        JsonNode params = msg.has("params") ? msg.get("params") : MAPPER.createObjectNode();
        sendJson(ex, 200, response(msg.get("id"), params));
    }

    private static String response(JsonNode id, JsonNode result) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("jsonrpc", "2.0");
        o.set("id", id);
        o.set("result", result);
        return MAPPER.writeValueAsString(o);
    }

    private static JsonNode idOf(String body) {
        return MAPPER.readTree(body).get("id");
    }

    private static void sendJson(HttpExchange ex, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
    }

    private static ObjectNode obj(String k, Object v) {
        ObjectNode o = MAPPER.createObjectNode();
        o.set(k, MAPPER.valueToTree(v));
        return o;
    }

    private static ObjectNode initializeParams() {
        ObjectNode p = MAPPER.createObjectNode();
        p.put("protocolVersion", "2025-11-25");
        p.putObject("capabilities");
        p.putObject("clientInfo").put("name", "gateway-test").put("version", "0");
        return p;
    }

    private static JsonNode result(CompletableFuture<JsonRpcMessage> f) throws Exception {
        JsonRpcMessage m = f.get(10, SECONDS);
        assertThat(m).isInstanceOf(Response.class);
        return ((Response) m).result();
    }

    private static int errorCode(CompletableFuture<JsonRpcMessage> f) throws Exception {
        JsonRpcMessage m = f.get(10, SECONDS);
        assertThat(m).isInstanceOf(ErrorResponse.class);
        assertThat(((ErrorResponse) m).id()).as("gateway errors carry a null id").isNull();
        return ((ErrorResponse) m).code();
    }

    private List<Recorded> posts() {
        return recorded.stream().filter(r -> r.method().equals("POST")).toList();
    }

    // ---- against the real SDK server -----------------------------------------------------------

    @Test void initializeCapturesSessionAndListsTools() throws Exception {
        try (ConfigurableApplicationContext crm = new SpringApplicationBuilder(MockCrmApplication.class)
                .run("--server.port=0")) {
            String port = crm.getEnvironment().getProperty("local.server.port");
            startTransport(URI.create("http://127.0.0.1:" + port + "/mcp"));

            JsonNode init = result(t.request("initialize", initializeParams(), SECONDS_5));
            assertThat(init.get("serverInfo").get("name").asString()).isEqualTo("mock-crm");
            t.notify("notifications/initialized", null);

            // The SDK server rejects requests without the session id, so a result proves it was captured.
            JsonNode tools = result(t.request("tools/list", null, SECONDS_5));
            assertThat(tools.get("tools")).hasSize(3);
            t.close(); // DELETE against the real server must not throw
        }
    }

    // ---- headers and session tracking --------------------------------------------------------------

    @Test void sessionHeaderAndProtocolVersionSentOnFollowUps() throws Exception {
        startTransport(stubEndpoint());
        result(t.request("initialize", initializeParams(), SECONDS_5));
        t.notify("notifications/initialized", null);
        result(t.request("tools/list", null, SECONDS_5));

        List<Recorded> posts = posts();
        assertThat(posts).hasSize(3);
        Recorded init = posts.get(0);
        assertThat(init.headers().getFirst("Mcp-Session-Id")).isNull();
        assertThat(init.headers().getFirst("Accept")).isEqualTo("application/json, text/event-stream");
        assertThat(init.headers().getFirst("Content-Type")).startsWith("application/json");
        // The notification is sent before the request issued after it.
        assertThat(posts.get(1).body()).contains("notifications/initialized");
        for (Recorded later : posts.subList(1, 3)) {
            assertThat(later.headers().getFirst("Mcp-Session-Id")).isEqualTo("s-123");
            assertThat(later.headers().getFirst("MCP-Protocol-Version")).isEqualTo("2025-11-25");
            assertThat(later.headers().getFirst("Accept")).isEqualTo("application/json, text/event-stream");
        }
    }

    @Test void invalidSessionIdFailsInitialize() throws Exception {
        handler = (ex, body) -> {
            ex.getResponseHeaders().add("Mcp-Session-Id", "has space");
            sendJson(ex, 200, response(idOf(body), MAPPER.createObjectNode()));
        };
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("initialize", initializeParams(), SECONDS_5))).isEqualTo(-32001);
    }

    @Test void notFoundWithSessionMeansSessionLost() throws Exception {
        var restarts = new AtomicInteger();
        startTransport(stubEndpoint()).onRestart(restarts::incrementAndGet);
        result(t.request("initialize", initializeParams(), SECONDS_5));
        assertThat(restarts.get()).isZero();

        handler = (ex, body) -> ex.sendResponseHeaders(404, -1);
        assertThat(errorCode(t.request("tools/list", null, SECONDS_5))).isEqualTo(-32001);
        assertThat(restarts.get()).isEqualTo(1);

        handler = HttpDownstreamTransportTest::defaultHandler;
        result(t.request("ping", null, SECONDS_5));
        assertThat(posts().getLast().headers().getFirst("Mcp-Session-Id")).as("lost session id is cleared").isNull();
    }

    @Test void notFoundWithSessionSignalsConnectionLostBeforeRestartAndBeforeTheCallFails() throws Exception {
        var signals = new CopyOnWriteArrayList<String>();
        startTransport(stubEndpoint());
        t.onConnectionLost(() -> signals.add("lost pending=" + t.pendingCount()));
        t.onRestart(() -> signals.add("restart"));
        result(t.request("initialize", initializeParams(), SECONDS_5));
        handler = (ex, body) -> ex.sendResponseHeaders(404, -1);
        assertThat(errorCode(t.request("tools/list", null, SECONDS_5))).isEqualTo(-32001);
        assertThat(signals).containsExactly("lost pending=1", "restart");
    }

    /**
     * A call admitted on session s-1 whose exchange is still waiting when the session is lost and a
     * new one (s-2) is established must go out on s-1 (404 ⇒ -32001, no second loss signal), never on
     * s-2, whose handshake the caller did not wait for.
     */
    @Test void callIsPinnedToTheSessionItWasAdmittedOn() throws Exception {
        var inits = new AtomicInteger();
        var releaseY = new CountDownLatch(1);
        var releaseInit2 = new CountDownLatch(1);
        var releaseInitialized = new CountDownLatch(1);
        var initializedSeen = new AtomicInteger();
        var callSessions = new CopyOnWriteArrayList<String>();
        handler = (ex, body) -> {
            JsonNode msg = MAPPER.readTree(body);
            String method = msg.path("method").asString("");
            switch (method) {
                case "initialize" -> {
                    int n = inits.incrementAndGet();
                    if (n == 2) hold(releaseInit2);
                    ex.getResponseHeaders().add("Mcp-Session-Id", "s-" + n);
                    sendJson(ex, 200, response(msg.get("id"), MAPPER.readTree("{\"protocolVersion\":\"2025-11-25\"}")));
                }
                case "notifications/initialized" -> {
                    if (initializedSeen.incrementAndGet() == 1) hold(releaseInitialized);
                    ex.sendResponseHeaders(202, -1);
                }
                case "tools/list" -> { // Y: held, then the server has dropped s-1
                    hold(releaseY);
                    ex.sendResponseHeaders(404, -1);
                }
                default -> { // X
                    String session = ex.getRequestHeaders().getFirst("Mcp-Session-Id");
                    callSessions.add(session);
                    if ("s-2".equals(session)) sendJson(ex, 200, response(msg.get("id"), MAPPER.createObjectNode()));
                    else ex.sendResponseHeaders(404, -1);
                }
            }
        };
        var signals = new AtomicInteger();
        startTransport(stubEndpoint()).onConnectionLost(signals::incrementAndGet);
        result(t.request("initialize", initializeParams(), SECONDS_5)); // s-1
        var y = t.request("tools/list", null, SECONDS_5);              // in flight on s-1, held
        var init2 = t.request("initialize", initializeParams(), SECONDS_5); // held until s-1 is gone
        t.notify("notifications/initialized", null);                  // held: later requests wait for it
        var x = t.request("tools/call", null, SECONDS_5);              // admitted on s-1, waiting

        releaseY.countDown();
        assertThat(errorCode(y)).isEqualTo(-32001);
        assertThat(signals.get()).isEqualTo(1);
        releaseInit2.countDown();
        result(init2);                                                  // s-2 is now the session
        releaseInitialized.countDown();

        assertThat(errorCode(x)).isEqualTo(-32001);
        assertThat(callSessions).containsExactly("s-1");
        assertThat(signals.get()).as("a stale session's 404 is not a new loss").isEqualTo(1);
    }

    private void hold(CountDownLatch latch) {
        try {
            if (!latch.await(10, SECONDS) || release.getCount() == 0) throw new IllegalStateException("not released");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** After negotiating an older allow-listed version, every later message carries that version. */
    @Test void negotiatedProtocolVersionIsSentOnFollowUps() throws Exception {
        handler = (ex, body) -> {
            if ("POST".equals(ex.getRequestMethod()) && body.contains("\"initialize\"")) {
                ex.getResponseHeaders().add("Mcp-Session-Id", "s-1");
                sendJson(ex, 200, response(idOf(body), MAPPER.readTree("{\"protocolVersion\":\"2025-06-18\"}")));
            } else {
                defaultHandler(ex, body);
            }
        };
        t = new HttpDownstreamTransport(stubEndpoint(), client, ONE_MIB); // the client starts it
        var mcp = new DownstreamClient("crm", t, SECONDS_5);
        mcp.connect();
        assertThat(mcp.callTool("x", null)).isInstanceOf(Response.class);
        t.close();
        await().atMost(SECONDS_5).until(() -> recorded.stream().anyMatch(r -> r.method().equals("DELETE")));
        List<Recorded> followUps = List.copyOf(recorded).subList(1, recorded.size());
        assertThat(followUps).extracting(r -> r.method() + " " + r.headers().getFirst("MCP-Protocol-Version"))
                .containsExactly("POST 2025-06-18", "POST 2025-06-18", "DELETE 2025-06-18");
    }

    @Test void notFoundWithoutSessionIsUnavailableWithoutRestart() throws Exception {
        var restarts = new AtomicInteger();
        handler = (ex, body) -> ex.sendResponseHeaders(404, -1);
        startTransport(stubEndpoint()).onRestart(restarts::incrementAndGet);
        assertThat(errorCode(t.request("initialize", initializeParams(), SECONDS_5))).isEqualTo(-32001);
        assertThat(restarts.get()).isZero();
    }

    // ---- response bodies -------------------------------------------------------------------------

    @Test void sseResponseIsParsed() throws Exception {
        handler = (ex, body) -> {
            String id = idOf(body).toString();
            String sse = ": comment line\n"
                    + "retry: 1000\n"
                    + "event: message\n"
                    + "id: evt-1\n"
                    + "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{\"p\":1}}\n\n"
                    + "data: {\"jsonrpc\":\"2.0\",\"id\":\"srv-1\",\"method\":\"roots/list\"}\r\n\r\n"
                    // the response's JSON split over two data lines (joined with \n, which is JSON whitespace)
                    + "data: {\"jsonrpc\":\"2.0\",\"id\":" + id + ",\n"
                    + "data:\"result\":{\"ok\":true}}\n\n"
                    + "data: {\"jsonrpc\":\"2.0\",\"method\":\"notifications/after\"}\n\n";
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write(sse.getBytes(UTF_8));
        };
        var received = new CopyOnWriteArrayList<JsonRpcMessage>();
        startTransport(stubEndpoint()).onServerMessage(received::add);

        assertThat(result(t.request("tools/call", null, SECONDS_5))).isEqualTo(obj("ok", true));
        assertThat(received).hasSize(2); // nothing after the response is read
        assertThat(received.get(0)).isInstanceOfSatisfying(Notification.class,
                n -> assertThat(n.method()).isEqualTo("notifications/progress"));
        assertThat(received.get(1)).isInstanceOfSatisfying(Request.class,
                r -> assertThat(r.method()).isEqualTo("roots/list"));
    }

    @Test void sseStreamEndingWithoutResponseIsUnavailable() throws Exception {
        handler = (ex, body) -> {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            ex.getResponseBody().write("data: {\"jsonrpc\":\"2.0\",\"method\":\"n\"}\n\n".getBytes(UTF_8));
        };
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32001);
    }

    @Test void jsonResponseWithWrongIdIsUnavailable() throws Exception {
        handler = (ex, body) -> sendJson(ex, 200, response(MAPPER.getNodeFactory().numberNode(999_999), obj("x", 1)));
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32001);
    }

    @Test void downstreamErrorPassesThroughWithWireId() throws Exception {
        handler = (ex, body) -> sendJson(ex, 200,
                "{\"jsonrpc\":\"2.0\",\"id\":" + idOf(body) + ",\"error\":{\"code\":-32601,\"message\":\"nope\"}}");
        startTransport(stubEndpoint());
        JsonRpcMessage m = t.request("nope", null, SECONDS_5).get(10, SECONDS);
        assertThat(m).isInstanceOfSatisfying(ErrorResponse.class, e -> {
            assertThat(e.code()).isEqualTo(-32601);
            assertThat(e.id().isIntegralNumber()).isTrue();
        });
    }

    @Test void non2xxStatusIsUnavailable() throws Exception {
        handler = (ex, body) -> sendJson(ex, 500, response(idOf(body), obj("x", 1)));
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32001);
    }

    @Test void acceptedWithoutBodyIsUnavailableForRequests() throws Exception {
        handler = (ex, body) -> ex.sendResponseHeaders(202, -1);
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32001);
    }

    @Test void unexpectedContentTypeIsUnavailable() throws Exception {
        handler = (ex, body) -> {
            byte[] bytes = response(idOf(body), obj("x", 1)).getBytes(UTF_8);
            ex.getResponseHeaders().set("Content-Type", "text/html");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
        };
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32001);
    }

    @Test void contentTypeParametersAreAllowed() throws Exception {
        handler = (ex, body) -> {
            byte[] bytes = response(idOf(body), obj("x", 1)).getBytes(UTF_8);
            ex.getResponseHeaders().set("Content-Type", "Application/JSON; charset=utf-8");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
        };
        startTransport(stubEndpoint());
        assertThat(result(t.request("tools/call", null, SECONDS_5))).isEqualTo(obj("x", 1));
    }

    // ---- size cap --------------------------------------------------------------------------------

    /** A valid JSON response padded with trailing whitespace to exactly {@code size} bytes. */
    private static byte[] paddedResponse(JsonNode id, int size) {
        String json = response(id, obj("x", 1));
        return (json + " ".repeat(size - json.length())).getBytes(UTF_8);
    }

    @Test void bodyAtCapIsAccepted() throws Exception {
        handler = (ex, body) -> {
            byte[] bytes = paddedResponse(idOf(body), ONE_MIB);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
        };
        startTransport(stubEndpoint());
        assertThat(result(t.request("tools/call", null, SECONDS_5))).isEqualTo(obj("x", 1));
    }

    @Test void oversizedBodyBlocked() throws Exception {
        handler = (ex, body) -> {
            byte[] bytes = paddedResponse(idOf(body), ONE_MIB + 1);
            ex.getResponseHeaders().set("Content-Type", "application/json");
            ex.sendResponseHeaders(200, bytes.length);
            ex.getResponseBody().write(bytes);
        };
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32003);
    }

    /**
     * Serves {@code prefix} then an endless body. If the transport drained instead of aborting, the
     * call would hit its timeout (-32002) and the stub would never see its writes fail.
     */
    private CountDownLatch endlessBody(String contentType, String prefix) {
        var writeFailed = new CountDownLatch(1);
        handler = (ex, body) -> {
            ex.getResponseHeaders().set("Content-Type", contentType);
            ex.sendResponseHeaders(200, 0);
            OutputStream out = ex.getResponseBody();
            byte[] chunk = "x".repeat(64 * 1024).getBytes(UTF_8);
            try {
                out.write(prefix.getBytes(UTF_8));
                while (true) out.write(chunk);
            } catch (IOException e) {
                writeFailed.countDown();
            }
        };
        return writeFailed;
    }

    @Test @Timeout(20) void endlessJsonBodyIsAbortedAtCap() throws Exception {
        CountDownLatch writeFailed = endlessBody("application/json", "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"");
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, Duration.ofSeconds(10)))).isEqualTo(-32003);
        assertThat(writeFailed.await(10, SECONDS)).as("response body aborted, not drained").isTrue();
    }

    @Test @Timeout(20) void endlessSseEventIsAbortedAtCap() throws Exception {
        CountDownLatch writeFailed = endlessBody("text/event-stream", "data: {\"jsonrpc\":\"2.0\",\"id\":1,\"result\":\"");
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, Duration.ofSeconds(10)))).isEqualTo(-32003);
        assertThat(writeFailed.await(10, SECONDS)).as("event stream aborted, not drained").isTrue();
    }

    @Test void sseEventSplitOverManyDataLinesIsCappedInTotal() throws Exception {
        handler = (ex, body) -> {
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            String line = "data: " + " ".repeat(1023) + "\n"; // each line far below the cap
            OutputStream out = ex.getResponseBody();
            out.write(("data: {\"jsonrpc\":\"2.0\",\"id\":" + idOf(body) + ",\"result\":{}\n").getBytes(UTF_8));
            for (int i = 0; i < 1100; i++) out.write(line.getBytes(UTF_8)); // ~1.1 MiB in one event
            out.write("data: }\n\n".getBytes(UTF_8));
        };
        startTransport(stubEndpoint());
        assertThat(errorCode(t.request("tools/call", null, SECONDS_5))).isEqualTo(-32003);
    }

    // ---- availability, timeouts, lifecycle ---------------------------------------------------------

    @Test void connectionRefusedIsUnavailable() throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = socket.getLocalPort();
        }
        startTransport(URI.create("http://127.0.0.1:" + port + "/mcp"));
        assertThat(errorCode(t.request("initialize", initializeParams(), SECONDS_5))).isEqualTo(-32001);
    }

    @Test void requestBeforeStartIsUnavailable() throws Exception {
        t = new HttpDownstreamTransport(stubEndpoint(), client, ONE_MIB);
        assertThat(errorCode(t.request("ping", null, SECONDS_5))).isEqualTo(-32001);
        assertThat(recorded).isEmpty();
    }

    @Test void requestNeverBlocksCallerAndTimesOut() throws Exception {
        handler = (ex, body) -> {
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        startTransport(stubEndpoint());
        long start = System.nanoTime();
        CompletableFuture<JsonRpcMessage> f = t.request("tools/call", null, Duration.ofMillis(300));
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
        assertThat(f).isNotDone();
        assertThat(errorCode(f)).isEqualTo(-32002);
        assertThat(t.pendingCount()).isZero(); // removed before completing
    }

    @Test void closeFailsPendingAndSendsDelete() throws Exception {
        startTransport(stubEndpoint());
        result(t.request("initialize", initializeParams(), SECONDS_5));
        handler = (ex, body) -> {
            if ("DELETE".equals(ex.getRequestMethod())) {
                ex.sendResponseHeaders(200, -1);
                return;
            }
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        CompletableFuture<JsonRpcMessage> f = t.request("tools/call", null, Duration.ofSeconds(30));
        t.close();
        assertThat(errorCode(f)).isEqualTo(-32001);
        assertThat(t.pendingCount()).isZero();

        Recorded delete = recorded.stream().filter(r -> r.method().equals("DELETE")).findFirst().orElseThrow();
        assertThat(delete.headers().getFirst("Mcp-Session-Id")).isEqualTo("s-123");
        assertThat(delete.headers().getFirst("MCP-Protocol-Version")).isEqualTo("2025-11-25");
        assertThat(errorCode(t.request("ping", null, SECONDS_5))).isEqualTo(-32001);
    }

    @Test void closeWithoutSessionSendsNoDelete() throws Exception {
        startTransport(stubEndpoint());
        t.close();
        assertThat(recorded).isEmpty();
    }

    private long notificationPosts() {
        return posts().stream().filter(r -> !MAPPER.readTree(r.body()).has("id")).count();
    }

    @Test @Timeout(20) void slowNotificationsDoNotDelayRequests() throws Exception {
        handler = (ex, body) -> {
            if (!MAPPER.readTree(body).has("id")) {
                try {
                    Thread.sleep(2000); // slow to acknowledge notifications
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            defaultHandler(ex, body);
        };
        startTransport(stubEndpoint());
        for (int i = 0; i < 5; i++) t.notify("notifications/progress", obj("i", i));
        long start = System.nanoTime();
        assertThat(result(t.request("ping", null, SECONDS_5))).isEqualTo(MAPPER.createObjectNode());
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(1500));
    }

    @Test @Timeout(20) void oneWaySendsBeyondCapAreDropped() throws Exception {
        handler = (ex, body) -> {
            if (!MAPPER.readTree(body).has("id")) {
                try {
                    release.await(); // hold every notification in flight
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            defaultHandler(ex, body);
        };
        startTransport(stubEndpoint());
        for (int i = 0; i <= HttpDownstreamTransport.MAX_ONE_WAY_IN_FLIGHT; i++) {
            t.notify("notifications/progress", obj("i", i));
        }
        long deadline = System.nanoTime() + SECONDS_5.toNanos();
        while (notificationPosts() < HttpDownstreamTransport.MAX_ONE_WAY_IN_FLIGHT && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        Thread.sleep(300); // give a wrongly admitted 65th send time to arrive
        assertThat(notificationPosts()).isEqualTo(HttpDownstreamTransport.MAX_ONE_WAY_IN_FLIGHT);
        // Requests are unaffected by the held notifications.
        assertThat(result(t.request("ping", null, SECONDS_5))).isEqualTo(MAPPER.createObjectNode());
    }

    @Test void respondPostsResponseWithSession() throws Exception {
        startTransport(stubEndpoint());
        result(t.request("initialize", initializeParams(), SECONDS_5));
        t.respond(new Response(MAPPER.getNodeFactory().stringNode("srv-1"), obj("roots", List.of())));
        long deadline = System.nanoTime() + SECONDS_5.toNanos();
        while (posts().size() < 2 && System.nanoTime() < deadline) Thread.sleep(20);
        Recorded reply = posts().get(1);
        assertThat(MAPPER.readTree(reply.body()).get("id").asString()).isEqualTo("srv-1");
        assertThat(reply.headers().getFirst("Mcp-Session-Id")).isEqualTo("s-123");
    }
}
