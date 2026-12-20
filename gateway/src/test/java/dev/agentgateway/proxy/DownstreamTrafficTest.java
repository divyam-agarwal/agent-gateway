package dev.agentgateway.proxy;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.downstream.StdioDownstreamTransport;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.FakeStdioServer;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.TestIdentity;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Downstream→agent traffic (ADR-0003) against a real stdio child ({@link FakeStdioServer} as server
 * {@code fs}): list_changed relayed once on agents' GET streams, progress relayed on the call's own
 * POST stream under the agent's token, logging dropped, server-initiated requests refused.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
@DirtiesContext
@Timeout(60)
class DownstreamTrafficTest {
    /** No database in this test: the agent its tokens name is registered and ACTIVE. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry().active("test", "test-agent");
    }

    private static final String SESSION = "Mcp-Session-Id";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final Duration QUIET = Duration.ofMillis(750);

    private static Path record;
    private static StdioDownstreamTransport fake;

    @TestBean DownstreamRegistry registry;
    @Autowired TestRestTemplate http;
    @Autowired AgentEventStreams streams;
    @LocalServerPort int port;

    private final HttpClient sseClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final List<AgentStream> openStreams = new java.util.concurrent.CopyOnWriteArrayList<>();

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "test");
        // Every test here is one principal and few end their sessions; its cap is SessionBindingTest's subject.
        r.add("gateway.sessions.per-principal-max", () -> "1000");
    }

    private static String token() {
        return TestIdentity.token("test", "alice", "test-agent");
    }

    static DownstreamRegistry registry() {
        try {
            record = Files.createTempFile("fake-stdio-received", ".jsonl");
            fake = new StdioDownstreamTransport(FakeStdioServer.command(),
                    Map.of("FAKE_TOOLS", "echo_tool,emit-list-changed,progress,ask-sampling,log,die",
                            "FAKE_RECORD", record.toString()),
                    1_048_576);
            DownstreamClient client = new DownstreamClient("fs", fake, Duration.ofSeconds(10));
            client.connect();
            return new DownstreamRegistry(List.of(client));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @AfterAll static void stopFake() throws IOException {
        if (fake != null) fake.close();
        if (record != null) Files.deleteIfExists(record);
    }

    @AfterEach void closeStreams() {
        // shutdownNow drops the connections; the server notices on its next write.
        openStreams.forEach(AgentStream::close);
        sseClient.shutdownNow();
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static HttpHeaders headers(String sessionId, String accept) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(HttpHeaders.ACCEPT, accept);
        if (sessionId != null) h.set(SESSION, sessionId);
        h.setBearerAuth(token());
        return h;
    }

    private ResponseEntity<String> post(String sessionId, String accept, String body) {
        return http.exchange("/mcp", HttpMethod.POST, new HttpEntity<>(body, headers(sessionId, accept)), String.class);
    }

    private ResponseEntity<String> post(String sessionId, String body) {
        return post(sessionId, "application/json, text/event-stream", body);
    }

    private String initialize() {
        ResponseEntity<String> r = post(null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
                 "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getHeaders().getFirst(SESSION);
    }

    private ResponseEntity<String> call(String session, String tool, String arguments, String meta) {
        return post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"c1\",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + arguments + (meta == null ? "" : ",\"_meta\":" + meta) + "}}");
    }

    private static JsonNode json(String body) {
        return MAPPER.readTree(body);
    }

    private List<String> toolNames(String session) {
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}");
        List<String> names = new ArrayList<>();
        json(r.getBody()).get("result").get("tools").forEach(t -> names.add(t.get("name").asString()));
        return names;
    }

    /** The JSON of each {@code data:} line of an SSE body, in order. */
    private static List<JsonNode> sseData(String body) {
        List<JsonNode> events = new ArrayList<>();
        for (String line : body.split("\n", -1)) {
            if (line.startsWith("data:")) events.add(json(line.substring(5).strip()));
        }
        return events;
    }

    private static List<String> recorded() {
        try {
            return Files.readAllLines(record, UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The last tools/call line the fake received for {@code tool}. */
    private static JsonNode lastForwardedCall(String tool) {
        List<String> lines = recorded();
        for (int i = lines.size() - 1; i >= 0; i--) {
            JsonNode line = json(lines.get(i));
            if ("tools/call".equals(line.path("method").asString(null))
                    && tool.equals(line.path("params").path("name").asString(null))) {
                return line;
            }
        }
        throw new AssertionError("fake never received a call to " + tool);
    }

    /**
     * An agent's long-lived GET stream on its own client, read on a background thread into a queue of
     * data payloads. Closing shuts the client down, which drops the connection without waiting.
     */
    private static final class AgentStream {
        final HttpClient client;
        final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
        volatile boolean ended;

        AgentStream(HttpClient client, HttpResponse<Stream<String>> response) {
            this.client = client;
            Thread.ofVirtual().start(() -> {
                try (Stream<String> lines = response.body()) {
                    lines.forEach(line -> {
                        if (line.startsWith("data:")) events.add(json(line.substring(5).strip()));
                    });
                } catch (RuntimeException e) {
                    // closed by the test
                } finally {
                    ended = true;
                }
            });
        }

        JsonNode next(Duration wait) throws InterruptedException {
            return events.poll(wait.toMillis(), TimeUnit.MILLISECONDS);
        }

        void close() {
            client.shutdownNow();
        }
    }

    private HttpResponse<Stream<String>> get(String session, String accept) throws Exception {
        return get(sseClient, session, accept);
    }

    private HttpResponse<Stream<String>> get(HttpClient client, String session, String accept) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp")).GET()
                .header("Authorization", "Bearer " + token());
        if (accept != null) b.header("Accept", accept);
        if (session != null) b.header(SESSION, session);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofLines());
    }

    private AgentStream openStream(String session) throws Exception {
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        HttpResponse<Stream<String>> r = get(client, session, "text/event-stream");
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        AgentStream s = new AgentStream(client, r);
        openStreams.add(s);
        return s;
    }

    private static String bodyOf(HttpResponse<Stream<String>> r) {
        try (Stream<String> lines = r.body()) {
            return String.join("\n", lines.toList());
        }
    }

    // ---- list_changed ----------------------------------------------------------------------------

    @Test void listChangedIsCoalescedAndBroadcast() throws Exception {
        String a = initialize();
        String b = initialize();
        AgentStream streamA = openStream(a);
        AgentStream streamB = openStream(b);
        assertThat(toolNames(a)).doesNotContain("fs.added_one");

        ResponseEntity<String> r = call(a, "fs.emit-list-changed", "{\"add\":\"added_one\"}", null);
        assertThat(r.getStatusCode().value()).isEqualTo(200);

        for (AgentStream s : List.of(streamA, streamB)) {
            JsonNode event = s.next(Duration.ofSeconds(5));
            assertThat(event).isNotNull();
            assertThat(event.get("jsonrpc").asString()).isEqualTo("2.0");
            assertThat(event.get("method").asString()).isEqualTo("notifications/tools/list_changed");
            assertThat(event.has("id")).isFalse();
        }
        // The downstream sent two, 50 ms apart: the agent gets one.
        assertThat(streamA.next(QUIET)).isNull();
        assertThat(streamB.next(Duration.ZERO)).isNull();
        // The catalog was refreshed before the agent was told.
        assertThat(toolNames(b)).contains("fs.added_one");
    }

    @Test void restartedDownstreamWithDifferentToolsTellsAgentsOnce() throws Exception {
        String a = initialize();
        AgentStream stream = openStream(a);
        call(a, "fs.emit-list-changed", "{\"add\":\"added_two\"}", null);
        assertThat(stream.next(Duration.ofSeconds(5))).isNotNull();
        assertThat(stream.next(QUIET)).isNull();
        assertThat(toolNames(a)).contains("fs.added_two");

        // The child exits; the restarted one has not added the tool, so its list differs.
        call(a, "fs.die", "{}", null);
        JsonNode event = stream.next(Duration.ofSeconds(15));
        assertThat(event).as("list_changed after the re-handshake").isNotNull();
        assertThat(event.get("method").asString()).isEqualTo("notifications/tools/list_changed");
        assertThat(stream.next(QUIET)).as("exactly one").isNull();
        assertThat(toolNames(a)).doesNotContain("fs.added_two").contains("fs.echo_tool");
    }

    // ---- progress --------------------------------------------------------------------------------

    @Test void progressRelayedWithAgentsToken() {
        String session = initialize();
        ResponseEntity<String> r = call(session, "fs.progress", "{}", "{\"progressToken\":\"p-1\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getContentType().isCompatibleWith(MediaType.TEXT_EVENT_STREAM)).isTrue();
        assertThat(r.getBody()).contains("event: message\n");

        List<JsonNode> events = sseData(r.getBody());
        assertThat(events).hasSize(4); // the unknown-token notification is dropped
        for (int i = 0; i < 3; i++) {
            JsonNode n = events.get(i);
            assertThat(n.get("method").asString()).isEqualTo("notifications/progress");
            assertThat(n.has("id")).isFalse();
            JsonNode params = n.get("params");
            assertThat(params.get("progressToken").asString()).isEqualTo("p-1");
            assertThat(params.get("progress").asInt()).isEqualTo(i + 1);
            assertThat(params.get("total").asInt()).isEqualTo(3);
            assertThat(params.get("message").asString()).isEqualTo("step " + (i + 1));
            assertThat(params.has("extra")).isFalse();
        }
        JsonNode last = events.get(3);
        assertThat(last.get("id").asString()).isEqualTo("c1");
        JsonNode downstreamToken = last.get("result").get("structuredContent").get("receivedToken");
        // The downstream saw the gateway's own token, never the agent's.
        assertThat(downstreamToken.isString()).isTrue();
        assertThat(downstreamToken.asString()).isNotEqualTo("p-1");
        assertThat(lastForwardedCall("progress").get("params").get("_meta").get("progressToken"))
                .isEqualTo(downstreamToken);
    }

    @Test void integerProgressTokenComesBackAsTheSameInteger() {
        String session = initialize();
        ResponseEntity<String> r = call(session, "fs.progress", "{}", "{\"progressToken\":12345678901234567890}");
        List<JsonNode> events = sseData(r.getBody());
        assertThat(events).hasSize(4);
        assertThat(events.getFirst().get("params").get("progressToken").toString()).isEqualTo("12345678901234567890");
        assertThat(events.get(3).get("result").get("structuredContent").get("receivedToken").isString()).isTrue();
    }

    /** No usable token or no event-stream Accept: a plain JSON answer, and no token reaches the downstream. */
    @Test void progressNotRelayedWithoutUsableTokenOrEventStream() {
        String session = initialize();
        for (String meta : List.of("{\"progressToken\":{\"x\":1}}", "{\"progressToken\":true}",
                "{\"progressToken\":1.5}", "{\"progressToken\":null}")) {
            ResponseEntity<String> r = call(session, "fs.progress", "{}", meta);
            assertThat(r.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).as(meta).isTrue();
            JsonNode body = json(r.getBody());
            assertThat(body.get("id").asString()).isEqualTo("c1");
            assertThat(body.get("result").get("structuredContent").get("receivedToken").isMissingNode()
                    || body.get("result").get("structuredContent").get("receivedToken").isNull()).as(meta).isTrue();
            assertThat(lastForwardedCall("progress").get("params").get("_meta").has("progressToken")).as(meta).isFalse();
        }
        ResponseEntity<String> jsonOnly = post(session, "application/json", "{\"jsonrpc\":\"2.0\",\"id\":\"c2\","
                + "\"method\":\"tools/call\",\"params\":{\"name\":\"fs.progress\",\"arguments\":{},"
                + "\"_meta\":{\"progressToken\":\"p-2\",\"keep\":\"me\"}}}");
        assertThat(jsonOnly.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        assertThat(json(jsonOnly.getBody()).get("id").asString()).isEqualTo("c2");
        JsonNode forwardedMeta = lastForwardedCall("progress").get("params").get("_meta");
        assertThat(forwardedMeta.has("progressToken")).isFalse();
        assertThat(forwardedMeta.get("keep").asString()).isEqualTo("me");
    }

    @Test void relayedProgressIsCappedPerCall() {
        String session = initialize();
        ResponseEntity<String> r = call(session, "fs.progress", "{\"count\":1100}", "{\"progressToken\":\"many\"}");
        List<JsonNode> events = sseData(r.getBody());
        assertThat(events.getLast().get("id").asString()).isEqualTo("c1");
        assertThat(events.getLast().has("result")).isTrue();
        assertThat(events.size() - 1).isEqualTo(McpEndpointController.MAX_RELAYED_PROGRESS);
    }

    // ---- refused and dropped downstream traffic --------------------------------------------------

    @Test void serverInitiatedSamplingRefused() {
        String session = initialize();
        for (String method : List.of("sampling/createMessage", "elicitation/create", "roots/list", "anything/else")) {
            ResponseEntity<String> r = call(session, "fs.ask-sampling", "{\"method\":\"" + method + "\"}", null);
            assertThat(r.getStatusCode().value()).isEqualTo(200);
            JsonNode reply = json(r.getBody()).get("result").get("structuredContent").get("reply");
            assertThat(reply.has("result")).as(method).isFalse();
            assertThat(reply.get("id").asString()).startsWith("s-");
            assertThat(reply.get("error").get("code").asInt()).as(method).isEqualTo(-32601);
            assertThat(reply.get("error").get("message").asString()).isEqualTo("Not permitted by gateway");
        }
    }

    /**
     * The stream is ordered and list_changed is only sent after its 250 ms window, so if the logging
     * notification had been forwarded it would arrive first.
     */
    @Test void loggingNotificationsNotForwarded() throws Exception {
        String session = initialize();
        AgentStream stream = openStream(session);
        assertThat(call(session, "fs.log", "{}", null).getStatusCode().value()).isEqualTo(200);
        call(session, "fs.emit-list-changed", "{\"add\":\"after_log\"}", null);
        JsonNode first = stream.next(Duration.ofSeconds(5));
        assertThat(first).isNotNull();
        assertThat(first.get("method").asString()).isEqualTo("notifications/tools/list_changed");
        assertThat(stream.next(QUIET)).isNull();
    }

    // ---- GET /mcp framing ------------------------------------------------------------------------

    @Test void getWithoutSseAcceptIs405() throws Exception {
        String session = initialize();
        for (String accept : new String[] {"application/json", null, "text/event-stream;q=0"}) {
            HttpResponse<Stream<String>> r = get(session, accept);
            assertThat(r.statusCode()).as(String.valueOf(accept)).isEqualTo(405);
            bodyOf(r);
        }
    }

    @Test void getRequiresALiveSession() throws Exception {
        HttpResponse<Stream<String>> missing = get(null, "text/event-stream");
        assertThat(missing.statusCode()).isEqualTo(400);
        assertThat(json(bodyOf(missing)).get("error").get("code").asInt()).isEqualTo(-32600);
        HttpResponse<Stream<String>> unknown = get("no-such-session", "text/event-stream");
        assertThat(unknown.statusCode()).isEqualTo(404);
        bodyOf(unknown);
    }

    /** Reconnect = replace: the new stream gets the next broadcast, the old one is ended. */
    @Test void secondGetReplacesTheFirstStream() throws Exception {
        String session = initialize();
        AgentStream first = openStream(session);
        AgentStream second = openStream(session);
        awaitEnded(first);
        call(session, "fs.emit-list-changed", "{\"add\":\"after_replace\"}", null);
        JsonNode event = second.next(Duration.ofSeconds(5));
        assertThat(event).isNotNull();
        assertThat(event.get("method").asString()).isEqualTo("notifications/tools/list_changed");
        assertThat(first.events).isEmpty();
    }

    /** A client that vanished without the gateway writing to it does not block the next GET. */
    @Test void getAfterClientVanishedSucceedsImmediately() throws Exception {
        String session = initialize();
        openStream(session).close(); // no server write happens before the reconnect
        AgentStream again = openStream(session);
        call(session, "fs.emit-list-changed", "{\"add\":\"after_vanish\"}", null);
        assertThat(again.next(Duration.ofSeconds(5))).isNotNull();
    }

    @Test void concurrentGetsLeaveExactlyOneLiveStream() throws Exception {
        String session = initialize();
        List<AgentStream> opened = new java.util.concurrent.CopyOnWriteArrayList<>();
        var start = new java.util.concurrent.CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    opened.add(openStream(session));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            }));
        }
        start.countDown();
        for (Thread t : threads) t.join();
        assertThat(opened).hasSize(20);
        // Other tests' sessions may still hold streams, so count this session's live ones below.
        assertThat(streams.hasStream(session)).isTrue();

        call(session, "fs.emit-list-changed", "{\"add\":\"after_race\"}", null);
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline && opened.stream().filter(s -> !s.ended).count() > 1) Thread.sleep(20);
        List<AgentStream> live = opened.stream().filter(s -> !s.ended).toList();
        assertThat(live).hasSize(1);
        assertThat(live.getFirst().next(Duration.ofSeconds(5))).isNotNull();
        assertThat(opened.stream().filter(s -> s != live.getFirst()).allMatch(s -> s.events.isEmpty())).isTrue();
    }

    private static void awaitEnded(AgentStream stream) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!stream.ended && System.nanoTime() < deadline) Thread.sleep(20);
        assertThat(stream.ended).isTrue();
    }

    @Test void deleteEndsTheSessionsStream() throws Exception {
        String session = initialize();
        AgentStream stream = openStream(session);
        ResponseEntity<String> deleted = http.exchange("/mcp", HttpMethod.DELETE,
                new HttpEntity<>(null, headers(session, "application/json")), String.class);
        assertThat(deleted.getStatusCode().value()).isEqualTo(204);
        awaitEnded(stream);
    }
}
