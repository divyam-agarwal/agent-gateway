package dev.agentgateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.TestIdentity;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * An MCP session belongs to the (tenant, user, agent) that initialized it. Any other caller, even
 * with a valid token for a registered agent, gets exactly the 404 an unknown id gets, so the session
 * id is not a credential and its existence is not revealed. Runs with the shipped per-principal cap
 * ({@code gateway.sessions.per-principal-max: 10} in application.yml).
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext
@Timeout(60)
class SessionBindingTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String SESSION = "Mcp-Session-Id";
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":"init-1","method":"initialize","params":{"protocolVersion":"2025-11-25",
             "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""";
    private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ping\"}";

    /** No database in this test: every agent the tokens name is registered and ACTIVE. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry()
                .active("acme", "coding-agent")
                .active("acme", "other-agent")
                .active("globex", "coding-agent");
    }

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "acme", "globex");
    }

    @Autowired AgentEventStreams streams;
    @LocalServerPort int port;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    /** Sessions this test created, with a token of their owner, ended after each test. */
    private final List<String[]> created = new CopyOnWriteArrayList<>();
    private final List<HttpClient> streamClients = new CopyOnWriteArrayList<>();

    @AfterEach void cleanUp() throws Exception {
        streamClients.forEach(HttpClient::shutdownNow);
        for (String[] s : created) send("DELETE", s[1], s[0], null, "application/json");
        client.shutdownNow();
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static String alice() {
        return TestIdentity.token("acme", "alice", "coding-agent");
    }

    private HttpResponse<String> send(String method, String token, String session, String body, String accept)
            throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Authorization", "Bearer " + token)
                .header("Accept", accept);
        if (session != null) b.header(SESSION, session);
        if (body != null) {
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String session, String body) throws Exception {
        return send("POST", token, session, body, "application/json, text/event-stream");
    }

    private HttpResponse<String> initializeRaw(String token) throws Exception {
        HttpResponse<String> r = post(token, null, INITIALIZE);
        r.headers().firstValue(SESSION).ifPresent(s -> created.add(new String[] {s, token}));
        return r;
    }

    private String initialize(String token) throws Exception {
        HttpResponse<String> r = initializeRaw(token);
        assertThat(r.statusCode()).isEqualTo(200);
        return r.headers().firstValue(SESSION).orElseThrow();
    }

    private void assertNotFound(HttpResponse<String> r) {
        assertThat(r.statusCode()).isEqualTo(404);
        assertThat(MAPPER.readTree(r.body()).get("error").get("code").asInt()).isEqualTo(-32600);
    }

    private void assertOwnerStillUses(String session) throws Exception {
        HttpResponse<String> r = post(alice(), session, PING);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(r.body()).get("result").isObject()).isTrue();
    }

    /** Headers that identify the response itself (time, connection) are not part of the comparison. */
    private static Map<String, List<String>> comparableHeaders(HttpResponse<String> r) {
        Map<String, List<String>> h = new HashMap<>(r.headers().map());
        h.remove("date");
        return h;
    }

    // ---- foreign sessions --------------------------------------------------------------------------

    @Test void sessionUsedByOtherUserIs404() throws Exception {
        String session = initialize(alice());
        assertNotFound(post(TestIdentity.token("acme", "bob", "coding-agent"), session, PING));
        assertOwnerStillUses(session);
    }

    @Test void sessionUsedByOtherAgentIs404() throws Exception {
        String session = initialize(alice());
        assertNotFound(post(TestIdentity.token("acme", "alice", "other-agent"), session, PING));
        assertOwnerStillUses(session);
    }

    @Test void sessionUsedFromOtherTenantIs404() throws Exception {
        String session = initialize(alice());
        // Same user name and client id, but another realm: a different principal.
        assertNotFound(post(TestIdentity.token("globex", "alice", "coding-agent"), session, PING));
        assertOwnerStillUses(session);
    }

    /** No existence oracle: on POST, GET and DELETE a foreign id is answered exactly as an unknown one. */
    @Test void foreign404IsIndistinguishableFromUnknown404() throws Exception {
        String session = initialize(alice());
        String bob = TestIdentity.token("acme", "bob", "coding-agent");
        String unknown = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"; // same shape as a real id
        String[][] requests = {
            {"POST", PING, "application/json, text/event-stream"},
            {"GET", null, "text/event-stream"},
            {"DELETE", null, "application/json"},
        };
        for (String[] req : requests) {
            HttpResponse<String> foreign = send(req[0], bob, session, req[1], req[2]);
            HttpResponse<String> missing = send(req[0], bob, unknown, req[1], req[2]);
            assertThat(foreign.statusCode()).as(req[0]).isEqualTo(404);
            assertThat(foreign.statusCode()).as(req[0]).isEqualTo(missing.statusCode());
            assertThat(comparableHeaders(foreign)).as(req[0]).isEqualTo(comparableHeaders(missing));
            assertThat(foreign.body()).as(req[0]).isEqualTo(missing.body());
        }
        assertOwnerStillUses(session);
    }

    @Test void foreignGetDoesNotStealTheStream() throws Exception {
        String session = initialize(alice());
        HttpClient owner = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        streamClients.add(owner);
        HttpResponse<Stream<String>> stream = owner.send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp")).GET()
                        .header("Authorization", "Bearer " + alice())
                        .header("Accept", "text/event-stream")
                        .header(SESSION, session)
                        .build(),
                HttpResponse.BodyHandlers.ofLines());
        assertThat(stream.statusCode()).isEqualTo(200);
        assertThat(streams.hasStream(session)).isTrue();

        HttpResponse<String> foreign = send("GET", TestIdentity.token("acme", "bob", "coding-agent"), session, null,
                "text/event-stream");
        assertNotFound(foreign);
        // Had the GET gone through, it would have replaced (and completed) the owner's stream.
        assertThat(streams.hasStream(session)).isTrue();
        assertThat(stream.body().findFirst()).hasValueSatisfying(line -> assertThat(line).contains("open")); // the owner's stream is still readable
    }

    @Test void foreignDeleteDoesNotTerminate() throws Exception {
        String session = initialize(alice());
        assertNotFound(send("DELETE", TestIdentity.token("acme", "bob", "coding-agent"), session, null,
                "application/json"));
        assertOwnerStillUses(session);
    }

    @Test void foreignReInitializeIs404() throws Exception {
        String session = initialize(alice());
        HttpResponse<String> r = post(TestIdentity.token("acme", "bob", "coding-agent"), session, INITIALIZE);
        assertNotFound(r);
        assertThat(r.headers().firstValue(SESSION)).isEmpty();
    }

    // ---- per-principal cap -------------------------------------------------------------------------

    @Test void eleventhInitializeIs429WithMinus32004() throws Exception {
        String capped = TestIdentity.token("acme", "capped-user", "coding-agent");
        List<String> sessions = new ArrayList<>();
        for (int i = 0; i < 10; i++) sessions.add(initialize(capped));

        HttpResponse<String> eleventh = initializeRaw(capped);
        assertThat(eleventh.statusCode()).isEqualTo(429);
        assertThat(eleventh.headers().firstValue(SESSION)).isEmpty();
        assertThat(eleventh.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        JsonNode body = MAPPER.readTree(eleventh.body());
        assertThat(body.get("jsonrpc").asString()).isEqualTo("2.0");
        assertThat(body.get("id").asString()).isEqualTo("init-1");
        assertThat(body.get("error").get("code").asInt()).isEqualTo(-32004);
        assertThat(body.get("error").get("message").asString()).isEqualTo("Too many sessions");

        // Other principals are unaffected, and ending one session frees a slot.
        initialize(TestIdentity.token("acme", "capped-user", "other-agent"));
        assertThat(send("DELETE", capped, sessions.getFirst(), null, "application/json").statusCode()).isEqualTo(204);
        initialize(capped);
    }

    // ---- same principal, new token ---------------------------------------------------------------

    @Test void newTokenSamePrincipalKeepsSession() throws Exception {
        String first = TestIdentity.builder("acme", "alice", "coding-agent")
                .claim("jti", UUID.randomUUID().toString()).build();
        String second = TestIdentity.builder("acme", "alice", "coding-agent")
                .claim("jti", UUID.randomUUID().toString()).build();
        assertThat(second).isNotEqualTo(first);
        String session = initialize(first);
        HttpResponse<String> r = post(second, session, PING);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(MAPPER.readTree(r.body()).get("id").asInt()).isEqualTo(9);
    }
}
