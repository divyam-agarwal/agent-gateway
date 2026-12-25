package dev.agentgateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.downstream.StdioDownstreamTransport;
import dev.agentgateway.testsupport.FakeStdioServer;
import dev.agentgateway.testsupport.KeycloakContainer;
import dev.agentgateway.testsupport.TestPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * M2 end to end against a real Keycloak importing the committed demo realms
 * ({@code deploy/keycloak/acme-realm.json}, {@code globex-realm.json}) and the real Postgres registry:
 * tokens are minted by Keycloak, not by the test, so this checks that the realm configuration produces
 * what the gateway requires ({@code aud} via the audience mapper, {@code typ=Bearer}, {@code azp},
 * {@code realm_access.roles}) without the gateway relaxing any rule. The fs downstream is
 * {@link FakeStdioServer}.
 *
 * <p>The tenants' {@code issuer} and {@code jwks-uri} come from the running container's mapped URL, the
 * same URL tokens are fetched through (dev-mode Keycloak derives {@code iss} from the request URL).
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("pgtest")
@DirtiesContext
@Timeout(180)
class KeycloakEndToEndTest {
    /** The audience the realms' audience mapper adds; must equal gateway.resource-id. */
    private static final String RESOURCE_ID = "http://localhost:8080/mcp";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
             "capabilities":{},"clientInfo":{"name":"e2e-agent","version":"1"}}}""";
    private static final String INITIALIZED = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
    private static final String TOOLS_LIST = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
    private static final String READ_HELLO = """
            {"jsonrpc":"2.0","id":3,"method":"tools/call",
             "params":{"name":"fs.read_text_file","arguments":{"path":"src/hello.txt"}}}""";

    private static final KeycloakContainer KEYCLOAK = new KeycloakContainer();

    @TestBean DownstreamRegistry downstreams;
    @Autowired JdbcClient jdbc;
    @LocalServerPort int port;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        KEYCLOAK.start();
        TestPostgres.register(r);
        r.add("gateway.resource-id", () -> RESOURCE_ID);
        List<String> realms = List.of("acme", "globex");
        for (int i = 0; i < realms.size(); i++) {
            String realm = realms.get(i);
            r.add("gateway.tenants[" + i + "].id", () -> realm);
            r.add("gateway.tenants[" + i + "].issuer", () -> KEYCLOAK.issuer(realm));
            r.add("gateway.tenants[" + i + "].jwks-uri", () -> KEYCLOAK.jwksUri(realm));
        }
    }

    @AfterAll static void stopKeycloak() {
        KEYCLOAK.stop();
    }

    static DownstreamRegistry downstreams() {
        try {
            var stdio = new StdioDownstreamTransport(FakeStdioServer.command(),
                    Map.of("FAKE_TOOLS", "read_text_file"), 1_048_576);
            DownstreamClient fs = new DownstreamClient("fs", stdio, Duration.ofSeconds(10));
            fs.connect();
            return new DownstreamRegistry(List.of(fs));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @BeforeEach void emptyRegistry() {
        jdbc.sql("delete from agent").update();
    }

    @AfterEach void close() {
        client.shutdownNow();
    }

    // ---- tokens from the demo realms (demo-only credentials, as committed in deploy/keycloak) -------

    private static JsonNode agentLogin(String realm, String clientId, String user, String scope) {
        return KEYCLOAK.passwordGrant(realm, clientId, "demo-only-" + realm + "-" + clientId + "-secret",
                user, "demo-only-" + user + "-password", scope);
    }

    private static String agentToken(String realm, String clientId, String user) {
        return agentLogin(realm, clientId, user, null).get("access_token").asString();
    }

    private static String adminToken(String realm) {
        String admin = realm + "-admin";
        return KEYCLOAK.passwordGrant(realm, "gateway-admin-cli", null, admin, "demo-only-" + admin + "-password", null)
                .get("access_token").asString();
    }

    private static JsonNode claims(String jwt) {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]));
    }

    private static JsonNode header(String jwt) {
        return MAPPER.readTree(Base64.getUrlDecoder().decode(jwt.split("\\.")[0]));
    }

    // ---- HTTP helpers -------------------------------------------------------------------------------

    private HttpResponse<String> admin(String token, String path, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** The user's real {@code sub} (a Keycloak UUID), from a token of theirs: owners are subs, not usernames. */
    private static String subOf(String realm, String user) {
        return claims(agentToken(realm, "coding-agent", user)).get("sub").asString();
    }

    /** Registers the agent client, owned by the realm's demo user (acme: alice, globex: carol). */
    private void register(String realm, String clientId) throws Exception {
        String owner = subOf(realm, realm.equals("acme") ? "alice" : "carol");
        HttpResponse<String> r = admin(adminToken(realm), "/admin/agents", MAPPER.writeValueAsString(
                Map.of("clientId", clientId, "displayName", "Demo " + clientId, "ownerSub", owner)));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(MAPPER.readTree(r.body()).get("ownerSub").asString()).isEqualTo(owner).isNotEqualTo("alice");
    }

    private HttpResponse<String> adminGet(String token, String path) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + token).GET();
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> mcp(String token, String session, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) {
            b.header("Mcp-Session-Id", session).header("MCP-Protocol-Version", "2025-11-25");
        }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** initialize + notifications/initialized; returns the session id. */
    private String openSession(String token) throws Exception {
        HttpResponse<String> init = mcp(token, null, INITIALIZE);
        assertThat(init.statusCode()).as(init.body()).isEqualTo(200);
        String session = init.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertThat(mcp(token, session, INITIALIZED).statusCode()).isEqualTo(202);
        return session;
    }

    /** The JSON-RPC message in a response, whether sent as JSON or as one SSE event. */
    private static JsonNode rpc(HttpResponse<String> r) {
        String body = r.body();
        if (r.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream")) {
            body = body.lines().filter(l -> l.startsWith("data:")).map(l -> l.substring(5).trim())
                    .reduce((first, last) -> last).orElseThrow();
        }
        return MAPPER.readTree(body);
    }

    // ---- tests --------------------------------------------------------------------------------------

    @Test void aliceCodingAgentFullFlow() throws Exception {
        register("acme", "coding-agent");
        String alice = agentToken("acme", "coding-agent", "alice");

        String session = openSession(alice);

        HttpResponse<String> list = mcp(alice, session, TOOLS_LIST);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(rpc(list).at("/result/tools").findValuesAsString("name")).contains("fs.read_text_file");

        HttpResponse<String> call = mcp(alice, session, READ_HELLO);
        assertThat(call.statusCode()).isEqualTo(200);
        JsonNode result = rpc(call).get("result");
        assertThat(result.at("/structuredContent/tool").asString()).isEqualTo("read_text_file");
        assertThat(result.at("/structuredContent/arguments/path").asString()).isEqualTo("src/hello.txt");
    }

    /**
     * The realm exports produce exactly what the gateway's validators require, checked on real tokens:
     * the gateway is configured for these claims and is not relaxed to fit them.
     */
    @Test void realKeycloakAccessTokenHasExpectedClaims() {
        String alice = agentToken("acme", "coding-agent", "alice");
        assertThat(header(alice).get("alg").asString()).isEqualTo("RS256");
        JsonNode claims = claims(alice);
        assertThat(claims.get("iss").asString()).isEqualTo(KEYCLOAK.issuer("acme"));
        assertThat(claims.get("typ").asString()).isEqualTo("Bearer");
        assertThat(claims.get("azp").asString()).isEqualTo("coding-agent");
        assertThat(claims.get("sub").asString()).isNotBlank();
        assertThat(claims.get("iat").isNumber()).isTrue();
        assertThat(claims.get("exp").isNumber()).isTrue();
        JsonNode aud = claims.get("aud"); // a string when there is one audience, else an array
        List<String> audiences = aud.isArray() ? aud.valueStream().map(JsonNode::asString).toList()
                : List.of(aud.asString());
        assertThat(audiences).contains(RESOURCE_ID);
        assertThat(claims.at("/realm_access/roles").valueStream().map(JsonNode::asString))
                .doesNotContain("gateway-admin");

        JsonNode admin = claims(adminToken("acme"));
        assertThat(admin.get("azp").asString()).isEqualTo("gateway-admin-cli");
        assertThat(admin.get("typ").asString()).isEqualTo("Bearer");
        assertThat(admin.at("/realm_access/roles").valueStream().map(JsonNode::asString)).contains("gateway-admin");
    }

    /**
     * acme-admin logs in through the agent client {@code coding-agent} (the realm allows it): that token
     * is the agent's, not an admin's. Two independent layers refuse it on {@code /admin/**}: the realm
     * does not copy realm roles into agent tokens ({@code fullScopeAllowed: false}), and the gateway
     * requires {@code azp} to be an admin client ({@code gateway.admin-clients}) on top of the role.
     */
    @Test void adminUserViaAgentClientIs403OnAdmin() throws Exception {
        register("acme", "coding-agent");
        String viaAgent = agentToken("acme", "coding-agent", "acme-admin");
        JsonNode claims = claims(viaAgent);
        assertThat(claims.get("azp").asString()).isEqualTo("coding-agent");
        assertThat(claims.at("/realm_access/roles").valueStream().map(JsonNode::asString))
                .doesNotContain("gateway-admin");

        assertThat(adminGet(viaAgent, "/admin/agents").statusCode()).isEqualTo(403);
        assertThat(admin(viaAgent, "/admin/agents/coding-agent/revoke", null).statusCode()).isEqualTo(403);
        // The same user through the admin client may administer.
        assertThat(adminGet(adminToken("acme"), "/admin/agents").statusCode()).isEqualTo(200);
        // And as an agent the token is fine on /mcp: it is a registered agent acting for that user.
        assertThat(mcp(viaAgent, null, INITIALIZE).statusCode()).isEqualTo(200);
    }

    /** The ID token of the same login is signed by the same realm key but is not an access token. */
    @Test void idTokenFromSameLoginIs401() throws Exception {
        register("acme", "coding-agent");
        JsonNode login = agentLogin("acme", "coding-agent", "alice", "openid");
        String idToken = login.get("id_token").asString();
        assertThat(claims(idToken).get("typ").asString()).isEqualTo("ID");

        HttpResponse<String> r = mcp(idToken, null, INITIALIZE);
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(r.headers().firstValue("WWW-Authenticate").orElse(""))
                .startsWith("Bearer").contains("error=\"invalid_token\"").contains("resource_metadata=");
        // The access token from the very same login is accepted.
        assertThat(mcp(login.get("access_token").asString(), null, INITIALIZE).statusCode()).isEqualTo(200);
    }

    @Test void unregisteredAgentIs403() throws Exception {
        register("acme", "coding-agent");
        HttpResponse<String> r = mcp(agentToken("acme", "support-agent", "alice"), null, INITIALIZE);
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(rpc(r).at("/error/code").asInt()).isEqualTo(-32005);
    }

    /** Same agent client id registered in both tenants; Globex's Carol still cannot use Alice's session. */
    @Test void globexTokenOnAcmeSessionIs404() throws Exception {
        register("acme", "coding-agent");
        register("globex", "coding-agent");
        String session = openSession(agentToken("acme", "coding-agent", "alice"));

        String carol = agentToken("globex", "coding-agent", "carol");
        assertThat(mcp(carol, session, TOOLS_LIST).statusCode()).isEqualTo(404);
        // Carol's own token works on her own session: the 404 is about ownership, not her token.
        assertThat(mcp(carol, openSession(carol), TOOLS_LIST).statusCode()).isEqualTo(200);
    }

    @Test void revokeThenCallIs403() throws Exception {
        register("acme", "coding-agent");
        String alice = agentToken("acme", "coding-agent", "alice");
        String session = openSession(alice);
        assertThat(mcp(alice, session, READ_HELLO).statusCode()).isEqualTo(200);

        HttpResponse<String> revoked = admin(adminToken("acme"), "/admin/agents/coding-agent/revoke", null);
        assertThat(revoked.statusCode()).isEqualTo(200);

        HttpResponse<String> after = mcp(alice, session, READ_HELLO);
        assertThat(after.statusCode()).isEqualTo(403);
        assertThat(rpc(after).at("/error/code").asInt()).isEqualTo(-32005);
    }
}
