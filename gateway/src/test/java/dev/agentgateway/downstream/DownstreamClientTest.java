package dev.agentgateway.downstream;

import static dev.agentgateway.testsupport.StubDownstreamTransport.result;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import dev.agentgateway.mockcrm.MockCrmApplication;
import dev.agentgateway.testsupport.FakeStdioServer;
import dev.agentgateway.testsupport.StubDownstreamTransport;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.IntNode;

@Timeout(30)
class DownstreamClientTest {
    private static final int ONE_MIB = 1_048_576;
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final JsonMapper mapper = JsonMapper.builder().build();
    private StdioDownstreamTransport stdio;

    @AfterEach void tearDown() {
        if (stdio != null) stdio.close();
    }

    private DownstreamClient fakeServer(Map<String, String> env) throws IOException {
        stdio = new StdioDownstreamTransport(FakeStdioServer.command(), env, ONE_MIB);
        DownstreamClient client = new DownstreamClient("fs", stdio, TIMEOUT);
        client.connect();
        return client;
    }

    private static JsonNode structured(JsonRpcMessage m) {
        assertThat(m).isInstanceOf(Response.class);
        return ((Response) m).result().get("structuredContent");
    }

    private static void assertUnavailable(JsonRpcMessage m) {
        assertThat(m).isInstanceOfSatisfying(ErrorResponse.class, e -> {
            assertThat(e.code()).isEqualTo(-32001);
            assertThat(e.id()).isNull();
        });
    }

    // ---- against FakeStdioServer ----------------------------------------------------------------

    /** The fake refuses tools/call until it has seen both initialize and notifications/initialized. */
    @Test void connectPerformsHandshake() throws Exception {
        DownstreamClient client = fakeServer(Map.of());
        assertThat(client.serverId()).isEqualTo("fs");
        assertThat(client.isAvailable()).isTrue();
        JsonNode s = structured(client.callTool("read_text_file", mapper.readTree("{\"path\":\"a\"}")));
        assertThat(s.get("tool").asString()).isEqualTo("read_text_file");
        assertThat(s.get("arguments")).isEqualTo(mapper.readTree("{\"path\":\"a\"}"));
        assertThat(s.get("initializeCount").asInt()).isEqualTo(1);
    }

    @Test void listToolsFollowsPagination() throws Exception {
        List<JsonNode> tools = fakeServer(Map.of()).listTools();
        assertThat(tools).extracting(t -> t.get("name").asString())
                .containsExactly("read_text_file", "files.read", "write_file");
    }

    /**
     * A respawned child is uninitialised. Between the restart signal and the end of the re-handshake,
     * calls fail fast with -32001 rather than reaching it; afterwards they succeed on the new process,
     * which has seen initialize.
     */
    @Test void reHandshakesAfterRestartAndFailsFastUntilDone() throws Exception {
        DownstreamClient client = fakeServer(Map.of("FAKE_INIT_DELAY_MS", "1000"));
        long firstPid = structured(client.callTool("echo", null)).get("pid").asLong();

        var duringWindow = new CopyOnWriteArrayList<JsonRpcMessage>();
        var restarted = new CountDownLatch(1);
        stdio.onRestart(() -> { // registered after the client's own listener, so runs after it
            duringWindow.add(client.callTool("echo", null));
            restarted.countDown();
        });

        assertUnavailable(client.callTool("die", null)); // the crash fails the in-flight call
        assertThat(restarted.await(10, TimeUnit.SECONDS)).isTrue();
        assertUnavailable(duringWindow.getFirst());

        long start = System.nanoTime();
        JsonRpcMessage early = client.callTool("echo", null); // re-handshake still sleeping in initialize
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofMillis(200));
        assertUnavailable(early);
        assertThat(client.isAvailable()).isFalse();

        await().atMost(Duration.ofSeconds(10)).until(client::isAvailable);
        JsonNode s = structured(client.callTool("echo", null));
        assertThat(s.get("pid").asLong()).isNotEqualTo(firstPid);
        assertThat(s.get("initializeCount").asInt()).isEqualTo(1);
    }

    /** The SDK-based mock CRM accepts our handshake (and answers protocol 2025-11-25) over HTTP. */
    @Test void connectsToMockCrmOverHttp() throws Exception {
        try (ConfigurableApplicationContext crm = new SpringApplicationBuilder(MockCrmApplication.class)
                .run("--server.port=0", "--logging.level.root=WARN");
             var http = new HttpDownstreamTransport(
                     URI.create("http://127.0.0.1:" + crm.getEnvironment().getProperty("local.server.port") + "/mcp"),
                     HttpClient.newHttpClient(), ONE_MIB)) {
            var client = new DownstreamClient("crm", http, TIMEOUT);
            client.connect();
            assertThat(client.isAvailable()).isTrue();
            assertThat(client.listTools()).hasSize(3);
        }
    }

    /**
     * Many callers race a crash. None of their tools/call may reach the respawned child before it is
     * initialised: the fake answers such a call with -32600 "not initialized", which must never appear.
     * Without the connection-lost gate this fails (verified by removing the client's listener).
     */
    @Test void noCallReachesRespawnedServerBeforeInitialize() throws Exception {
        stdio = new StdioDownstreamTransport(FakeStdioServer.command(), Map.of(), ONE_MIB);
        // Registered before the client's listener: holds the restart signal back for 300 ms after the
        // respawn, widening the window in which an ungated call could reach the fresh child.
        stdio.onRestart(() -> {
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        DownstreamClient client = new DownstreamClient("fs", stdio, TIMEOUT);
        client.connect();
        var restarted = new CountDownLatch(1);
        stdio.onRestart(restarted::countDown);
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        var bad = new CopyOnWriteArrayList<JsonRpcMessage>();
        var successesAfterRestart = new AtomicInteger();
        List<Thread> callers = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            callers.add(Thread.ofVirtual().start(() -> {
                while (!stop.get()) {
                    JsonRpcMessage m = client.callTool("echo", null);
                    if (m instanceof ErrorResponse e && e.code() != -32001) bad.add(m);
                    if (m instanceof Response && restarted.getCount() == 0) successesAfterRestart.incrementAndGet();
                    if (m instanceof ErrorResponse) {
                        try { Thread.sleep(1); } catch (InterruptedException ex) { return; }
                    }
                }
            }));
        }
        Thread.sleep(100);
        client.callTool("die", null);
        assertThat(restarted.await(10, TimeUnit.SECONDS)).isTrue();
        await().atMost(Duration.ofSeconds(10)).until(() -> successesAfterRestart.get() >= 200);
        stop.set(true);
        for (Thread t : callers) t.join();
        assertThat(bad).isEmpty();
    }

    // ---- against a stub transport ---------------------------------------------------------------

    @Test void handshakeSendsGatewayClientInfoThenInitialized() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> null);
        new DownstreamClient("crm", t, TIMEOUT).connect();
        assertThat(t.sent).containsExactly("initialize", "notifications/initialized");
        JsonNode init = t.sentParams.getFirst();
        assertThat(init.get("protocolVersion").asString()).isEqualTo("2025-11-25");
        assertThat(init.get("clientInfo").get("name").asString()).isEqualTo("agent-gateway");
        assertThat(init.get("capabilities").isObject()).isTrue();
    }

    @Test void connectFailsOnErrorOrUnsupportedProtocol() {
        var refused = new StubDownstreamTransport((m, p) -> new ErrorResponse(null, -32001, "down", null));
        var client = new DownstreamClient("crm", refused, TIMEOUT);
        assertThatThrownBy(client::connect).isInstanceOf(IOException.class);
        assertThat(client.isAvailable()).isFalse();

        var old = new StubDownstreamTransport((m, p) ->
                "initialize".equals(m) ? result("{\"protocolVersion\":\"2024-11-05\"}") : null);
        var oldClient = new DownstreamClient("crm", old, TIMEOUT);
        assertThatThrownBy(oldClient::connect).isInstanceOf(IOException.class).hasMessageContaining("2024-11-05");
        assertThat(old.sent).containsExactly("initialize"); // never sent initialized
    }

    @Test void downstreamErrorMessagesAreSanitizedBeforeTheyReachExceptionsAndLogs() {
        var forged = new StubDownstreamTransport((m, p) ->
                new ErrorResponse(null, -32001, "boom\r\nFORGED log line\u001b[31m " + "x".repeat(5000), null));
        var client = new DownstreamClient("crm", forged, TIMEOUT);
        assertThatThrownBy(client::connect).isInstanceOfSatisfying(IOException.class, e -> {
            assertThat(e.getMessage()).contains("boom").contains("FORGED").doesNotContain("\r", "\n", "\u001b");
            assertThat(e.getMessage().length()).isLessThan(400);
        });
    }

    @Test void callBeforeConnectFailsFastWithoutForwarding() {
        var t = new StubDownstreamTransport((m, p) -> null);
        assertUnavailable(new DownstreamClient("crm", t, TIMEOUT).callTool("x", null));
        assertThat(t.sent).isEmpty();
    }

    @Test void callToolSendsNameAndArgumentsAndReturnsDownstreamMessageAsIs() throws Exception {
        var error = new ErrorResponse(IntNode.valueOf(1), -32602, "bad args", mapper.readTree("{\"why\":1}"));
        var t = new StubDownstreamTransport((m, p) -> "tools/call".equals(m) ? error : null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        JsonNode args = mapper.readTree("{\"amount\":5}");
        assertThat(client.callTool("refund", args)).isSameAs(error);
        assertThat(t.sentParams.getLast()).isEqualTo(mapper.readTree("{\"name\":\"refund\",\"arguments\":{\"amount\":5}}"));
    }

    @Test void restartSignalGatesCallsUntilReHandshake() throws Exception {
        var initGate = new CompletableFuture<Void>();
        var inits = new AtomicInteger();
        var t = new StubDownstreamTransport((m, p) -> {
            if ("initialize".equals(m) && inits.incrementAndGet() > 1) initGate.join(); // hold the re-handshake
            return "tools/call".equals(m) ? result("{\"content\":[]}") : null;
        });
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        t.fireRestart();
        int sentBefore = t.sent.size();
        assertUnavailable(client.callTool("x", null));
        assertThatThrownBy(client::listTools).isInstanceOf(IOException.class);
        assertThat(sentSince(t, sentBefore)).doesNotContain("tools/call", "tools/list");

        initGate.complete(null);
        await().atMost(Duration.ofSeconds(5)).until(client::isAvailable);
        assertThat(client.callTool("x", null)).isInstanceOf(Response.class);
        assertThat(t.sent).containsSubsequence("initialize", "notifications/initialized", "initialize", "notifications/initialized");
    }

    /** A snapshot: a live subList view of the copy-on-write recording is invalidated by concurrent appends. */
    private static List<String> sentSince(StubDownstreamTransport t, int from) {
        List<String> snapshot = List.copyOf(t.sent);
        return snapshot.subList(from, snapshot.size());
    }

    @Test void connectionLossClosesTheGateUntilRestartAndReHandshake() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> "tools/call".equals(m) ? result("{\"content\":[]}") : null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        t.fireConnectionLost();
        int sentBefore = t.sent.size();
        assertUnavailable(client.callTool("x", null));
        Thread.sleep(100);
        assertThat(sentSince(t, sentBefore))
                .as("nothing, not even a handshake, goes out before the restart").isEmpty();
        t.fireRestart();
        await().atMost(Duration.ofSeconds(5)).until(client::isAvailable);
        assertThat(client.callTool("x", null)).isInstanceOf(Response.class);
    }

    @Test void initializedListenersRunAfterEverySuccessfulHandshake() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        var inits = new AtomicInteger();
        client.onInitialized(() -> {
            assertThat(client.isAvailable()).isTrue();
            inits.incrementAndGet();
        });
        client.connect();
        assertThat(inits.get()).isEqualTo(1);
        t.fireRestart();
        await().atMost(Duration.ofSeconds(5)).until(() -> inits.get() == 2);
    }

    /** Calls to a dead server must not turn into a stream of initialize requests. */
    @Test void onDemandHandshakesWaitOneSecondAfterAFailure() throws Exception {
        var inits = new AtomicInteger();
        var t = new StubDownstreamTransport((m, p) -> {
            if ("initialize".equals(m)) inits.incrementAndGet();
            return new ErrorResponse(null, -32001, "down", null);
        });
        var client = new DownstreamClient("crm", t, TIMEOUT);
        assertThatThrownBy(client::connect).isInstanceOf(IOException.class);
        long failedAt = System.nanoTime();
        for (int i = 0; i < 50; i++) assertUnavailable(client.callTool("x", null));
        Thread.sleep(300);
        assertThat(inits.get()).as("no on-demand handshake within 1 s of the failure").isEqualTo(1);

        Thread.sleep(Math.max(0, 1_100 - Duration.ofNanos(System.nanoTime() - failedAt).toMillis()));
        client.callTool("x", null);
        await().atMost(Duration.ofSeconds(5)).until(() -> inits.get() == 2);
        for (int i = 0; i < 50; i++) client.callTool("x", null);
        Thread.sleep(300);
        assertThat(inits.get()).isEqualTo(2);
    }

    @Test void reconnectStartsAndHandshakes() throws Exception {
        var up = new java.util.concurrent.atomic.AtomicBoolean();
        var t = new StubDownstreamTransport((m, p) ->
                "initialize".equals(m) && !up.get() ? new ErrorResponse(null, -32001, "down", null) : null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        assertThat(client.reconnect()).isFalse();
        up.set(true);
        assertThat(client.reconnect()).isTrue();
        assertThat(client.isAvailable()).isTrue();
    }

    @Test void acceptsAllowListedProtocolVersions() throws Exception {
        for (String version : new String[] {"2025-11-25", "2025-06-18"}) {
            var t = new StubDownstreamTransport((m, p) ->
                    "initialize".equals(m) ? result("{\"protocolVersion\":\"" + version + "\"}") : null);
            var client = new DownstreamClient("crm", t, TIMEOUT);
            client.connect();
            assertThat(client.isAvailable()).as(version).isTrue();
        }
    }

    @Test void handshakeSupersededByALaterRestartDoesNotMarkReady() throws Exception {
        var holdSecond = new CompletableFuture<Void>();
        var holdThird = new CompletableFuture<Void>();
        var inits = new AtomicInteger();
        var t = new StubDownstreamTransport((m, p) -> {
            if ("initialize".equals(m)) {
                int n = inits.incrementAndGet();
                if (n == 2) holdSecond.join();
                if (n == 3) holdThird.join();
            }
            return null;
        });
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        t.fireRestart(); // handshake #2 starts and blocks
        await().until(() -> inits.get() == 2);
        t.fireRestart(); // handshake #3 starts and blocks; #2 is now stale
        await().until(() -> inits.get() == 3);
        holdSecond.complete(null);
        Thread.sleep(200);
        assertThat(client.isAvailable()).isFalse(); // a stale handshake must not reopen the gate
        holdThird.complete(null);
        await().atMost(Duration.ofSeconds(5)).until(client::isAvailable);
    }

    @Test void listToolsStopsOnRepeatedCursor() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> {
            if (!"tools/list".equals(m)) return null;
            String cursor = p == null ? null : p.get("cursor").asString();
            if (cursor == null) return result("{\"tools\":[{\"name\":\"a\"}],\"nextCursor\":\"c1\"}");
            if ("c1".equals(cursor)) return result("{\"tools\":[{\"name\":\"b\"}],\"nextCursor\":\"c2\"}");
            return result("{\"tools\":[{\"name\":\"c\"}],\"nextCursor\":\"c1\"}"); // loops back
        });
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        assertThat(client.listTools()).extracting(n -> n.get("name").asString()).containsExactly("a", "b", "c");
    }

    @Test void listToolsStopsAfterOneHundredPages() throws Exception {
        var pages = new AtomicInteger();
        var t = new StubDownstreamTransport((m, p) -> "tools/list".equals(m)
                ? result("{\"tools\":[{\"name\":\"t" + pages.get() + "\"}],\"nextCursor\":\"c" + pages.incrementAndGet() + "\"}")
                : null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        assertThat(client.listTools()).hasSize(100);
        assertThat(pages.get()).isEqualTo(100);
    }

    @Test void listToolsFailsOnErrorOrMalformedPage() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> "tools/list".equals(m) ? result("{\"tools\":\"nope\"}") : null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        assertThatThrownBy(client::listTools).isInstanceOf(IOException.class);

        var e = new StubDownstreamTransport((m, p) -> "tools/list".equals(m) ? new ErrorResponse(null, -32002, "timeout", null) : null);
        var c2 = new DownstreamClient("crm", e, TIMEOUT);
        c2.connect();
        assertThatThrownBy(c2::listTools).isInstanceOf(IOException.class).hasMessageContaining("-32002");
    }

    // ---- server-initiated traffic (ADR-0003) -------------------------------------------------------

    private static Notification progress(String token, Object progress, String message) {
        var params = JsonMapper.builder().build().createObjectNode();
        params.put("progressToken", token);
        if (progress instanceof Integer i) params.put("progress", i); else params.put("progress", String.valueOf(progress));
        if (message != null) params.put("message", message);
        return new Notification("notifications/progress", params);
    }

    /** The token the downstream is given is the gateway's; progress under it comes back under the agent's. */
    @Test void progressIsRelayedUnderTheAgentsTokenWhileTheCallIsInFlight() throws Exception {
        var holder = new StubDownstreamTransport[1];
        var relayed = new CopyOnWriteArrayList<Notification>();
        holder[0] = new StubDownstreamTransport((m, p) -> {
            if (!"tools/call".equals(m)) return null;
            String gatewayToken = p.get("_meta").get("progressToken").asString();
            holder[0].fireServerMessage(progress(gatewayToken, 1, "half"));
            holder[0].fireServerMessage(progress(gatewayToken, "not a number", null));
            holder[0].fireServerMessage(progress(gatewayToken, 2, "x".repeat(DownstreamClient.MAX_PROGRESS_MESSAGE_CHARS + 1)));
            holder[0].fireServerMessage(progress("someone-elses", 3, null));
            return result("{\"content\":[]}");
        });
        var client = new DownstreamClient("crm", holder[0], TIMEOUT);
        client.connect();
        JsonNode meta = mapper.readTree("{\"progressToken\":7,\"trace\":\"t\"}");
        assertThat(client.callTool("slow", null, meta, relayed::add)).isInstanceOf(Response.class);

        JsonNode sentMeta = holder[0].sentParams.getLast().get("_meta");
        assertThat(sentMeta.get("progressToken").asString()).startsWith("gw-");
        assertThat(sentMeta.get("trace").asString()).isEqualTo("t");
        assertThat(meta.get("progressToken").asInt()).isEqualTo(7); // the agent's node is not modified
        assertThat(relayed).extracting(n -> n.params().toString()).containsExactly(
                "{\"progressToken\":7,\"progress\":1,\"message\":\"half\"}",
                "{\"progressToken\":7,\"progress\":2}");

        // After the call returns its token is unknown: late progress is dropped.
        holder[0].fireServerMessage(progress(sentMeta.get("progressToken").asString(), 9, null));
        assertThat(relayed).hasSize(2);
    }

    @Test void agentProgressTokenIsNeverForwarded() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> "tools/call".equals(m) ? result("{\"content\":[]}") : null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        client.connect();
        client.callTool("a", null, mapper.readTree("{\"progressToken\":\"agent\",\"k\":1}"));
        assertThat(t.sentParams.getLast().get("_meta").toString()).isEqualTo("{\"k\":1}");
        client.callTool("a", null, mapper.readTree("{\"progressToken\":{\"bad\":1}}"), n -> {});
        assertThat(t.sentParams.getLast().get("_meta").toString()).isEqualTo("{}");
    }

    @Test void serverInitiatedRequestsAreRefusedAndOtherNotificationsPassedOn() throws Exception {
        var t = new StubDownstreamTransport((m, p) -> null);
        var client = new DownstreamClient("crm", t, TIMEOUT);
        var notified = new CopyOnWriteArrayList<String>();
        client.onNotification(n -> notified.add(n.method()));
        client.connect();

        t.fireServerMessage(new Request(mapper.readTree("\"s1\""), "sampling/createMessage", null));
        t.fireServerMessage(new Request(IntNode.valueOf(2), "roots/list", null));
        t.fireServerMessage(new Notification("notifications/message", null));
        t.fireServerMessage(new Notification("notifications/tools/list_changed", null));

        assertThat(t.responded).containsExactly(
                new ErrorResponse(mapper.readTree("\"s1\""), -32601, "Not permitted by gateway", null),
                new ErrorResponse(IntNode.valueOf(2), -32601, "Not permitted by gateway", null));
        assertThat(notified).containsExactly("notifications/tools/list_changed");
    }
}
