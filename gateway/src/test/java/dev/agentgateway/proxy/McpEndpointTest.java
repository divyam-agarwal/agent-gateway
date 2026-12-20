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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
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
 * The agent-facing endpoint against a real stdio child ({@link FakeStdioServer} as server {@code fs},
 * tools {@code echo_tool} and {@code files.read}). The fake records every line it receives, so tests
 * assert what actually reached the downstream, and that denied messages never did.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
@DirtiesContext
class McpEndpointTest {
    /** No database in this test: the agent its tokens name is registered and ACTIVE. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry().active("test", "test-agent");
    }

    private static final String SESSION = "Mcp-Session-Id";
    private static final Duration DOWNSTREAM_TIMEOUT = Duration.ofSeconds(2);
    static final int TEST_SESSION_CAP = 100;
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static Path record;
    private static StdioDownstreamTransport fake;

    @TestBean DownstreamRegistry registry;
    @TestBean SessionManager sessions;
    @Autowired TestRestTemplate http;

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "test");
    }

    static DownstreamRegistry registry() {
        try {
            record = Files.createTempFile("fake-stdio-received", ".jsonl");
            fake = new StdioDownstreamTransport(FakeStdioServer.command(),
                    Map.of("FAKE_TOOLS", "echo_tool,files.read", "FAKE_RECORD", record.toString()), 1_048_576);
            DownstreamClient client = new DownstreamClient("fs", fake, DOWNSTREAM_TIMEOUT);
            client.connect();
            return new DownstreamRegistry(List.of(client));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A low global cap so the limit can be reached over HTTP; the production cap is tested in
     * SessionManagerTest. Every request here is one principal, so its own cap must not come first
     * (the per-principal cap is tested in SessionBindingTest).
     */
    static SessionManager sessions() {
        return new SessionManager(Clock.systemUTC(), TEST_SESSION_CAP, TEST_SESSION_CAP + 1, SessionManager.IDLE_TIMEOUT);
    }

    @AfterAll static void stopFake() throws IOException {
        if (fake != null) fake.close();
        if (record != null) Files.deleteIfExists(record);
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static HttpHeaders headers(String sessionId) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(HttpHeaders.ACCEPT, "application/json, text/event-stream");
        if (sessionId != null) h.set(SESSION, sessionId);
        h.setBearerAuth(TestIdentity.token("test", "alice", "test-agent"));
        return h;
    }

    private ResponseEntity<String> send(HttpMethod method, HttpHeaders headers, String body) {
        return http.exchange("/mcp", method, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> post(String sessionId, String body) {
        return send(HttpMethod.POST, headers(sessionId), body);
    }

    private ResponseEntity<String> initializeRaw() {
        return post(null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
                 "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""");
    }

    private String initialize() {
        ResponseEntity<String> r = initializeRaw();
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        return r.getHeaders().getFirst(SESSION);
    }

    private static JsonNode json(ResponseEntity<String> r) {
        return MAPPER.readTree(r.getBody());
    }

    private ResponseEntity<String> call(String session, String id, String tool, String arguments) {
        return post(session, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}");
    }

    private static int recordedCount() {
        return recorded().size();
    }

    /** Raw lines the fake received, in order. */
    private static List<String> recorded() {
        try {
            return Files.readAllLines(record, UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static List<String> recordedSince(int mark) {
        List<String> all = recorded();
        return new ArrayList<>(all.subList(mark, all.size()));
    }

    private static void assertJsonRpcError(ResponseEntity<String> r, int status, String id, int code) {
        assertThat(r.getStatusCode().value()).isEqualTo(status);
        assertThat(r.getHeaders().getContentType()).isNotNull();
        assertThat(r.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        JsonNode body = json(r);
        assertThat(body.get("jsonrpc").asString()).isEqualTo("2.0");
        assertThat(body.get("id").toString()).isEqualTo(id);
        assertThat(body.get("error").get("code").asInt()).isEqualTo(code);
    }

    // ---- initialize and sessions -------------------------------------------------------------------

    @Test void initializeReturnsSessionAndCapabilities() {
        ResponseEntity<String> r = initializeRaw();
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getContentType().isCompatibleWith(MediaType.APPLICATION_JSON)).isTrue();
        String session = r.getHeaders().getFirst(SESSION);
        assertThat(session).matches("[A-Za-z0-9_-]{43}"); // 32 bytes, base64url, no padding
        JsonNode body = json(r);
        assertThat(body.get("id").toString()).isEqualTo("1");
        JsonNode result = body.get("result");
        assertThat(result.get("protocolVersion").asString()).isEqualTo("2025-11-25");
        assertThat(result.get("capabilities").get("tools").get("listChanged").asBoolean()).isTrue();
        assertThat(result.get("serverInfo").get("name").asString()).isEqualTo("agent-gateway");
        assertThat(result.get("serverInfo").get("version").isString()).isTrue();
    }

    @Test void initializeWithOtherProtocolVersionIsAnsweredWithOurs() {
        ResponseEntity<String> r = post(null, """
                {"jsonrpc":"2.0","id":"i","method":"initialize","params":{"protocolVersion":"2024-11-05",
                 "capabilities":{},"clientInfo":{"name":"old-agent","version":"1"}}}""");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(json(r).get("result").get("protocolVersion").asString()).isEqualTo("2025-11-25");
    }

    @Test void sessionIdsAreDistinct() {
        assertThat(initialize()).isNotEqualTo(initialize());
    }

    @Test void reInitializeOnLiveSessionIs400() {
        String session = initialize();
        ResponseEntity<String> r = post(session, """
                {"jsonrpc":"2.0","id":2,"method":"initialize","params":{"protocolVersion":"2025-11-25",
                 "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""");
        assertJsonRpcError(r, 400, "2", -32600);
    }

    @Test void requestWithoutSessionIs400() {
        ResponseEntity<String> r = post(null, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\"}");
        assertJsonRpcError(r, 400, "7", -32600);
    }

    @Test void unknownSessionIs404() {
        ResponseEntity<String> r = post("no-such-session", "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(404);
    }

    @Test void wrongProtocolVersionHeaderIs400() {
        String session = initialize();
        HttpHeaders h = headers(session);
        h.set("MCP-Protocol-Version", "2025-06-18");
        ResponseEntity<String> r = send(HttpMethod.POST, h, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}");
        assertJsonRpcError(r, 400, "3", -32600);
    }

    @Test void matchingProtocolVersionHeaderIsAccepted() {
        String session = initialize();
        HttpHeaders h = headers(session);
        h.set("MCP-Protocol-Version", "2025-11-25");
        ResponseEntity<String> r = send(HttpMethod.POST, h, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
    }

    @Test void pingReturnsEmptyResult() {
        String session = initialize();
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"p\",\"method\":\"ping\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(json(r).get("id").asString()).isEqualTo("p");
        assertThat(json(r).get("result").isObject()).isTrue();
        assertThat(json(r).get("result").isEmpty()).isTrue();
    }

    @Test void deleteTerminatesSession() {
        String session = initialize();
        assertThat(send(HttpMethod.DELETE, headers(session), null).getStatusCode().value()).isEqualTo(204);
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(404);
        assertThat(send(HttpMethod.DELETE, headers(session), null).getStatusCode().value()).isEqualTo(404);
        assertThat(send(HttpMethod.DELETE, headers(null), null).getStatusCode().value()).isEqualTo(400);
    }

    /** The global cap still bounds session state, whoever the callers are. */
    @Test void initializeBeyondSessionCapIs503() {
        List<String> created = new ArrayList<>();
        try {
            ResponseEntity<String> r = null;
            for (int i = 0; i <= TEST_SESSION_CAP; i++) {
                r = initializeRaw();
                if (r.getStatusCode().value() != 200) break;
                created.add(r.getHeaders().getFirst(SESSION));
            }
            assertJsonRpcError(r, 503, "1", -32001);
            assertThat(r.getHeaders().getFirst(SESSION)).isNull();
        } finally {
            created.forEach(s -> send(HttpMethod.DELETE, headers(s), null));
        }
        assertThat(initializeRaw().getStatusCode().value()).isEqualTo(200);
    }

    // ---- tools ---------------------------------------------------------------------------------

    @Test void toolsListIsNamespaced() {
        String session = initialize();
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        List<String> names = new ArrayList<>();
        json(r).get("result").get("tools").forEach(t -> names.add(t.get("name").asString()));
        assertThat(names).containsExactlyInAnyOrder("fs.echo_tool", "fs.files.read");
        assertThat(json(r).get("id").asInt()).isEqualTo(5);
    }

    @Test void toolsCallForwardsOriginalNameAndKeepsAgentId() {
        String session = initialize();
        int mark = recordedCount();
        ResponseEntity<String> r = call(session, "\"abc\"", "fs.echo_tool", "{\"text\":\"hi\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(body.get("id").toString()).isEqualTo("\"abc\"");
        assertThat(body.get("result").get("structuredContent").get("tool").asString()).isEqualTo("echo_tool");

        List<String> seen = recordedSince(mark);
        assertThat(seen).hasSize(1);
        JsonNode forwarded = MAPPER.readTree(seen.getFirst());
        assertThat(forwarded.get("method").asString()).isEqualTo("tools/call");
        assertThat(forwarded.get("params").get("name").asString()).isEqualTo("echo_tool");
        assertThat(forwarded.get("params").get("arguments")).isEqualTo(MAPPER.readTree("{\"text\":\"hi\"}"));
        assertThat(forwarded.get("id").toString()).isNotEqualTo("\"abc\""); // agent ids never reach downstream
    }

    /** Large integer ids come back with exactly the digits the agent sent. */
    @Test void numericAgentIdRoundTripsExactly() {
        String session = initialize();
        ResponseEntity<String> r = call(session, "12345678901234567890123", "fs.echo_tool", "{}");
        assertThat(r.getBody()).contains("\"id\":12345678901234567890123");
    }

    @Test void argumentsAndMetaAreForwardedByteForByte() {
        String session = initialize();
        int mark = recordedCount();
        ResponseEntity<String> r = post(session, """
                {"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"fs.echo_tool",
                 "arguments":{"amount": 1.10000000000000000001},"_meta":{"trace":"t-1"}}}""");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        List<String> seen = recordedSince(mark);
        assertThat(seen).hasSize(1);
        assertThat(seen.getFirst())
                .contains("\"arguments\":{\"amount\":1.10000000000000000001}")
                .contains("\"_meta\":{\"trace\":\"t-1\"}");
    }

    @Test void dottedToolNameRoutes() {
        String session = initialize();
        int mark = recordedCount();
        ResponseEntity<String> r = call(session, "1", "fs.files.read", "{\"path\":\"a\"}");
        assertThat(json(r).get("result").get("structuredContent").get("tool").asString()).isEqualTo("files.read");
        assertThat(MAPPER.readTree(recordedSince(mark).getFirst()).get("params").get("name").asString())
                .isEqualTo("files.read");
    }

    @Test void unknownToolIs32602() {
        String session = initialize();
        int mark = recordedCount();
        assertJsonRpcError(call(session, "4", "fs.nope", "{}"), 200, "4", -32602);
        assertJsonRpcError(call(session, "5", "other.echo_tool", "{}"), 200, "5", -32602);
        assertJsonRpcError(call(session, "6", "echo_tool", "{}"), 200, "6", -32602);
        assertThat(recordedSince(mark)).isEmpty();
    }

    @Test void malformedToolsCallParamsAre32602() {
        String session = initialize();
        int mark = recordedCount();
        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\"}"), 200, "1", -32602);
        assertJsonRpcError(post(session,
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":5}}"), 200, "2", -32602);
        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"fs.echo_tool\",\"arguments\":[1]}}"), 200, "3", -32602);
        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"fs.echo_tool\",\"_meta\":\"x\"}}"), 200, "4", -32602);
        assertThat(recordedSince(mark)).isEmpty();
    }

    @Test void downstreamTimeoutSurfacesAs32002() {
        String session = initialize();
        ResponseEntity<String> r = call(session, "\"slow\"", "fs.echo_tool", "{\"sleepMs\":" + (DOWNSTREAM_TIMEOUT.toMillis() * 3) + "}");
        assertJsonRpcError(r, 200, "\"slow\"", -32002);
    }

    // ---- default deny ----------------------------------------------------------------------------

    /**
     * Denied messages are answered by the gateway alone. The follow-up call proves the fake was reading:
     * stdio is ordered, so anything forwarded earlier would be recorded before it.
     */
    @Test void deniedMethodIs32601AndNeverReachesDownstream() {
        String session = initialize();
        int mark = recordedCount();
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"id\":11,\"method\":\"resources/list\"}");
        assertJsonRpcError(r, 200, "11", -32601);
        assertThat(json(r).get("error").get("message").asString()).isEqualTo("Method not permitted by gateway");
        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"id\":12,\"method\":\"Tools/Call\"}"), 200, "12", -32601);

        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/roots/list_changed\"}"),
                400, "null", -32601);
        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"result\":{}}"), 400, "null", -32600);
        assertJsonRpcError(post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"error\":{\"code\":1,\"message\":\"x\"}}"),
                400, "null", -32600);

        call(session, "13", "fs.echo_tool", "{}");
        List<String> seen = recordedSince(mark);
        assertThat(seen).hasSize(1);
        assertThat(MAPPER.readTree(seen.getFirst()).get("params").get("name").asString()).isEqualTo("echo_tool");
    }

    @Test void initializedNotificationIs202() {
        String session = initialize();
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
        assertThat(r.getStatusCode().value()).isEqualTo(202);
        assertThat(r.getBody()).isNull();
    }

    // ---- HTTP framing ----------------------------------------------------------------------------

    @Test void unparseableBodyIs400ParseError() {
        String session = initialize();
        assertJsonRpcError(post(session, "{not json"), 400, "null", -32700);
        assertJsonRpcError(post(session, "[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]"), 400, "null", -32600);
        assertJsonRpcError(post(session, "{\"id\":8,\"method\":\"ping\"}"), 400, "8", -32600);
    }

    @Test void invalidUtf8Is400ParseError() {
        HttpHeaders h = headers(initialize());
        ResponseEntity<String> r = http.exchange("/mcp", HttpMethod.POST,
                new HttpEntity<>(new byte[] {'{', (byte) 0xC3, '}'}, h), String.class);
        assertJsonRpcError(r, 400, "null", -32700);
    }

    @Test void nonJsonContentTypeIs415() {
        HttpHeaders h = headers(initialize());
        h.setContentType(MediaType.TEXT_PLAIN);
        assertThat(send(HttpMethod.POST, h, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").getStatusCode().value())
                .isEqualTo(415);
    }

    @Test void acceptWithoutJsonOrEventStreamIs406() {
        HttpHeaders h = headers(initialize());
        h.set(HttpHeaders.ACCEPT, "text/html");
        assertThat(send(HttpMethod.POST, h, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").getStatusCode().value())
                .isEqualTo(406);
    }

    @Test void acceptWithOnlyEventStreamIsAccepted() {
        HttpHeaders h = headers(initialize());
        h.set(HttpHeaders.ACCEPT, "text/event-stream");
        assertThat(send(HttpMethod.POST, h, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}").getStatusCode().value())
                .isEqualTo(200);
    }

    @Test void bodyOverOneMebibyteIs413() {
        String session = initialize();
        String padding = "x".repeat(1_048_576);
        ResponseEntity<String> r = post(session,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":{\"pad\":\"" + padding + "\"}}");
        assertThat(r.getStatusCode().value()).isEqualTo(413);
    }
}
