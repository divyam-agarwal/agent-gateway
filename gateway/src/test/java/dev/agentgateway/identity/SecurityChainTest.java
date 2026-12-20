package dev.agentgateway.identity;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import com.sun.net.httpserver.HttpServer;
import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.downstream.HttpDownstreamTransport;
import dev.agentgateway.downstream.StdioDownstreamTransport;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.FakeStdioServer;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.TestIdentity;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.InsufficientAuthenticationException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The security chain in front of {@code /mcp}: bearer tokens from the header only, the RFC 9728
 * challenge and metadata document, deny-by-default for every other path and dispatch, and the token
 * never leaving the gateway (not to downstreams, not to logs). Two tenants ({@code acme},
 * {@code globex}); two downstreams that record what they receive: a stdio fake ({@code fs}) and an
 * HTTP one on a JDK server ({@code crm}).
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
class SecurityChainTest {
    /** No database in this test: the agent its tokens name is registered and ACTIVE. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry().active("acme", "coding-agent").active("globex", "globex-agent");
    }

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String METADATA_PATH = "/.well-known/oauth-protected-resource/mcp";
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
             "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""";

    private static Path stdioRecord;
    private static StdioDownstreamTransport stdio;
    private static HttpServer httpDownstream;
    /** Every header value the HTTP downstream received, per request, as "name: value" lines. */
    private static final List<String> httpDownstreamHeaders = new CopyOnWriteArrayList<>();

    @TestBean DownstreamRegistry registry;
    @LocalServerPort int port;
    @Autowired BearerChallengeEntryPoint challenge;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "acme", "globex");
    }

    static DownstreamRegistry registry() {
        try {
            stdioRecord = Files.createTempFile("fake-stdio-received", ".jsonl");
            stdio = new StdioDownstreamTransport(FakeStdioServer.command(),
                    Map.of("FAKE_TOOLS", "echo_tool", "FAKE_RECORD", stdioRecord.toString()), 1_048_576);
            DownstreamClient fs = new DownstreamClient("fs", stdio, Duration.ofSeconds(5));
            fs.connect();

            httpDownstream = startHttpDownstream();
            URI endpoint = URI.create("http://127.0.0.1:" + httpDownstream.getAddress().getPort() + "/mcp");
            HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
            DownstreamClient crm = new DownstreamClient("crm",
                    new HttpDownstreamTransport(endpoint, http, 1_048_576), Duration.ofSeconds(5));
            crm.connect();
            return new DownstreamRegistry(List.of(fs, crm));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * A minimal Streamable HTTP MCP server with one tool, {@code lookup}: JSON responses only, no GET
     * stream. Records every request's headers.
     */
    private static HttpServer startHttpDownstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/mcp", ex -> {
            try (ex) {
                ex.getRequestHeaders().forEach((name, values) ->
                        values.forEach(v -> httpDownstreamHeaders.add(name + ": " + v)));
                String body = new String(ex.getRequestBody().readAllBytes(), UTF_8);
                if (!"POST".equals(ex.getRequestMethod())) {
                    ex.sendResponseHeaders(405, -1);
                    return;
                }
                JsonNode msg = MAPPER.readTree(body);
                if (!msg.has("id") || !msg.has("method")) {
                    ex.sendResponseHeaders(202, -1);
                    return;
                }
                String result = switch (msg.get("method").asString()) {
                    case "initialize" -> {
                        ex.getResponseHeaders().add("Mcp-Session-Id", "crm-session");
                        yield "{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}},"
                                + "\"serverInfo\":{\"name\":\"recording-crm\",\"version\":\"1\"}}";
                    }
                    case "tools/list" -> "{\"tools\":[{\"name\":\"lookup\",\"inputSchema\":{\"type\":\"object\"}}]}";
                    case "tools/call" -> "{\"content\":[{\"type\":\"text\",\"text\":\"found\"}]}";
                    default -> "{}";
                };
                byte[] bytes = ("{\"jsonrpc\":\"2.0\",\"id\":" + msg.get("id") + ",\"result\":" + result + "}")
                        .getBytes(UTF_8);
                ex.getResponseHeaders().set("Content-Type", "application/json");
                ex.sendResponseHeaders(200, bytes.length);
                ex.getResponseBody().write(bytes);
            }
        });
        server.start();
        return server;
    }

    @AfterAll static void stopDownstreams() throws IOException {
        if (stdio != null) stdio.close();
        if (stdioRecord != null) Files.deleteIfExists(stdioRecord);
        if (httpDownstream != null) httpDownstream.stop(0);
    }

    @AfterEach void closeClient() {
        client.shutdownNow();
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static String aliceToken() {
        return TestIdentity.token("acme", "alice", "coding-agent");
    }

    private String base() {
        return "http://localhost:" + port;
    }

    private String expectedMetadataUrl() {
        return "https://gateway.test.invalid" + METADATA_PATH;
    }

    private HttpRequest.Builder mcp(String pathAndQuery) {
        return HttpRequest.newBuilder(URI.create(base() + pathAndQuery))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream");
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String body) throws Exception {
        HttpRequest.Builder b = mcp("/mcp").POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) b.header("Authorization", "Bearer " + token);
        return send(b.build());
    }

    private String initialize(String token) throws Exception {
        HttpResponse<String> r = post(token, INITIALIZE);
        assertThat(r.statusCode()).isEqualTo(200);
        return r.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private HttpResponse<String> call(String token, String session, String tool) throws Exception {
        return send(mcp("/mcp")
                .header("Authorization", "Bearer " + token)
                .header("Mcp-Session-Id", session)
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                        + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":{}}}"))
                .build());
    }

    private void assertChallenge(HttpResponse<String> r, boolean tokenPresented) {
        assertThat(r.statusCode()).isEqualTo(401);
        List<String> challenges = r.headers().allValues("WWW-Authenticate");
        assertThat(challenges).hasSize(1);
        String expected = "Bearer resource_metadata=\"" + expectedMetadataUrl() + "\""
                + (tokenPresented ? ", error=\"invalid_token\"" : "");
        assertThat(challenges.getFirst()).isEqualTo(expected);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(MAPPER.readTree(r.body()).get("error").asString())
                .isEqualTo(tokenPresented ? "invalid_token" : "unauthorized");
    }

    // ---- 401 challenge ----------------------------------------------------------------------------

    @Test void postWithoutTokenIs401WithResourceMetadataAndNoErrorParam() throws Exception {
        assertChallenge(post(null, INITIALIZE), false);
    }

    @Test void postWithBadTokenIs401WithInvalidTokenError() throws Exception {
        assertChallenge(post("not-a-jwt", INITIALIZE), true);
        // Correctly signed, but for another resource: the internal reason stays out of the response.
        String wrongAudience = TestIdentity.builder("acme", "alice", "coding-agent")
                .claim("aud", List.of("https://other.test.invalid")).build();
        HttpResponse<String> r = post(wrongAudience, INITIALIZE);
        assertChallenge(r, true);
        assertThat(r.headers().firstValue("WWW-Authenticate").orElseThrow()).doesNotContain("error_description");
        assertThat(r.body()).doesNotContain("aud");
        // Signed by a key no tenant publishes.
        assertChallenge(post(TestIdentity.builder("acme", "alice", "coding-agent")
                .signingKey(TestIdentity.strayKey()).build(), INITIALIZE), true);
        // Issuer outside the allow-list.
        assertChallenge(post(TestIdentity.builder("acme", "alice", "coding-agent")
                .claim("iss", "https://evil.test.invalid/realms/acme").build(), INITIALIZE), true);
    }

    @Test void tokenInQueryStringIsIgnored() throws Exception {
        HttpResponse<String> r = send(mcp("/mcp?access_token=" + aliceToken())
                .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE)).build());
        assertChallenge(r, false);
    }

    /** Review Focus 2: no stream may open before authentication; the 401 is plain JSON. */
    @Test void unauthenticatedGetIs401NotAStream() throws Exception {
        String session = initialize(aliceToken());
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(base() + "/mcp"))
                .header("Accept", "text/event-stream")
                .header("Mcp-Session-Id", session)
                .GET().build());
        assertChallenge(r, false);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).doesNotContain("event-stream");
    }

    @Test void unauthenticatedDeleteIs401() throws Exception {
        String session = initialize(aliceToken());
        HttpResponse<String> r = send(mcp("/mcp").header("Mcp-Session-Id", session).DELETE().build());
        assertChallenge(r, false);
        // The session survived: the owner can still use it.
        HttpResponse<String> ping = send(mcp("/mcp")
                .header("Authorization", "Bearer " + aliceToken())
                .header("Mcp-Session-Id", session)
                .POST(HttpRequest.BodyPublishers.ofString("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"ping\"}"))
                .build());
        assertThat(ping.statusCode()).isEqualTo(200);
    }

    @Test void unknownPathRequiresAuth() throws Exception {
        assertChallenge(send(HttpRequest.newBuilder(URI.create(base() + "/nope")).GET().build()), false);
        assertChallenge(send(HttpRequest.newBuilder(URI.create(base() + "/actuator/env")).GET().build()), false);
        // Other well-known documents are not public either (the metadata document is exactly one path).
        assertChallenge(send(HttpRequest.newBuilder(
                URI.create(base() + "/.well-known/oauth-protected-resource/other")).GET().build()), false);
        assertChallenge(send(HttpRequest.newBuilder(URI.create(base() + "/.well-known/oauth-protected-resource"))
                .GET().build()), false);
        // The public chain does not read tokens: a valid one there is not "invalid", just not accepted.
        assertChallenge(send(HttpRequest.newBuilder(URI.create(base() + "/.well-known/oauth-protected-resource/other"))
                .header("Authorization", "Bearer " + aliceToken()).GET().build()), false);
        // Authenticated, an unmapped path is simply not found (the error dispatch keeps the caller).
        HttpResponse<String> authed = send(HttpRequest.newBuilder(URI.create(base() + "/nope"))
                .header("Authorization", "Bearer " + aliceToken()).GET().build());
        assertThat(authed.statusCode()).isEqualTo(404);
    }

    // ---- public paths -----------------------------------------------------------------------------

    @Test void healthAndMetadataArePublic() throws Exception {
        HttpResponse<String> health = send(HttpRequest.newBuilder(URI.create(base() + "/actuator/health")).GET().build());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"UP\"");
        HttpResponse<String> metadata = send(HttpRequest.newBuilder(URI.create(base() + METADATA_PATH)).GET().build());
        assertThat(metadata.statusCode()).isEqualTo(200);
        assertThat(metadata.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(metadata.headers().allValues("Cache-Control")).containsExactly("max-age=300");
    }

    @Test void metadataListsBothIssuersAndResource() throws Exception {
        HttpResponse<String> r = send(HttpRequest.newBuilder(URI.create(base() + METADATA_PATH)).GET().build());
        JsonNode doc = MAPPER.readTree(r.body());
        assertThat(doc.get("resource").asString()).isEqualTo(TestIdentity.RESOURCE_ID.toString());
        List<String> servers = new ArrayList<>();
        doc.get("authorization_servers").forEach(s -> servers.add(s.asString()));
        assertThat(servers).containsExactly(TestIdentity.issuer("acme"), TestIdentity.issuer("globex"));
        List<String> methods = new ArrayList<>();
        doc.get("bearer_methods_supported").forEach(s -> methods.add(s.asString()));
        assertThat(methods).containsExactly("header");
        assertThat(doc.has("scopes_supported")).isFalse();
    }

    // ---- authenticated ----------------------------------------------------------------------------

    @Test void validTokenReachesInitialize() throws Exception {
        HttpResponse<String> r = post(aliceToken(), INITIALIZE);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(r.body()).get("result").get("protocolVersion").asString()).isEqualTo("2025-11-25");
        // The second tenant's tokens work too.
        assertThat(post(TestIdentity.token("globex", "carol", "globex-agent"), INITIALIZE).statusCode()).isEqualTo(200);
    }

    @Test void downstreamNeverSeesAuthorizationHeader() throws Exception {
        String token = aliceToken();
        String session = initialize(token);
        HttpResponse<String> fs = call(token, session, "fs.echo_tool");
        assertThat(fs.statusCode()).isEqualTo(200);
        assertThat(fs.body()).contains("echo_tool");
        HttpResponse<String> crm = call(token, session, "crm.lookup");
        assertThat(crm.statusCode()).isEqualTo(200);
        assertThat(crm.body()).contains("found");

        List<String> stdioLines = Files.readAllLines(stdioRecord, UTF_8);
        assertThat(stdioLines).anyMatch(l -> l.contains("echo_tool"));
        assertThat(stdioLines).noneMatch(l -> l.contains(token));
        assertThat(httpDownstreamHeaders).anyMatch(h -> h.toLowerCase().startsWith("mcp-session-id"));
        assertThat(httpDownstreamHeaders).noneMatch(h -> h.toLowerCase().startsWith("authorization"));
        assertThat(httpDownstreamHeaders).noneMatch(h -> h.contains(token));
    }

    /** Log hygiene for reasons that might echo client input: token masked, no line breaks, capped. */
    @Test void loggedReasonIsSanitized() {
        String token = aliceToken();
        String[] parts = token.split("\\.");
        String logged = BearerChallengeEntryPoint.sanitize(
                "bad " + token + " sig=" + parts[2] + "\r\nFAKE log line", token);
        assertThat(logged).doesNotContain(token).doesNotContain(parts[2]).doesNotContain("\n").doesNotContain("\r");
        assertThat(logged).startsWith("bad [token] sig=[token]");
        assertThat(BearerChallengeEntryPoint.sanitize("x".repeat(1000), null)).hasSizeLessThan(310);
        assertThat(BearerChallengeEntryPoint.sanitize(null, null)).isEqualTo("(no detail)");
    }

    @Test void tokenNeverLogged(CapturedOutput output) throws Exception {
        String valid = aliceToken();
        String wrongAudience = TestIdentity.builder("acme", "alice", "coding-agent")
                .claim("aud", List.of("https://other.test.invalid")).build();
        assertChallenge(post(wrongAudience, INITIALIZE), true);
        assertChallenge(send(mcp("/mcp?access_token=" + valid)
                .POST(HttpRequest.BodyPublishers.ofString(INITIALIZE)).build()), false);
        String session = initialize(valid);
        assertThat(call(valid, session, "fs.echo_tool").statusCode()).isEqualTo(200);

        assertThat(output.getAll()).contains("aud does not include this resource"); // the reason is logged
        assertThat(output.getAll()).doesNotContain(valid).doesNotContain(wrongAudience);
        // Nor any of the token's three parts (e.g. the signature alone).
        for (String part : wrongAudience.split("\\.")) assertThat(output.getAll()).doesNotContain(part);
    }

    /** Never write a 401 into a response that is already committed (e.g. an open event stream). */
    @Test void challengeOnACommittedResponseWritesNothing(CapturedOutput output) throws Exception {
        MockHttpServletResponse committed = new MockHttpServletResponse();
        committed.setContentType("text/event-stream");
        committed.getWriter().write("event: message\n");
        committed.setCommitted(true);

        challenge.commence(new MockHttpServletRequest("GET", "/mcp"), committed,
                new InsufficientAuthenticationException("no token"));

        assertThat(committed.getStatus()).isEqualTo(200);
        assertThat(committed.getHeader("WWW-Authenticate")).isNull();
        assertThat(committed.getContentAsString()).isEqualTo("event: message\n");
        assertThat(output.getAll()).contains("not written: response already committed");
    }
}
