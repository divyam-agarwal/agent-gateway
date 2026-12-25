package dev.agentgateway.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.StubDownstreamTransport;
import dev.agentgateway.testsupport.TestIdentity;
import dev.agentgateway.testsupport.TestPostgres;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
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
 * The admin API over HTTP against the real {@code JdbcAgentRegistry} on Postgres: the access rule (role
 * {@code gateway-admin} and a token issued to the admin client {@code gateway-admin-cli}), tenant
 * scoping (tenant always from the token), validation before the registry, and that a revocation is in
 * force for the agent's very next {@code /mcp} request.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("pgtest")
@DirtiesContext
@Timeout(60)
class AdminAgentsControllerTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
             "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""";
    private static final String TOOLS_LIST = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
    /** Owners are users' {@code sub} values (Keycloak: UUIDs), never usernames (spec §6.1). */
    private static final String ALICE_SUB = "3f2a9c1e-7b4d-4e8a-9f61-2c5d8b0a4e17";
    private static final String BOB_SUB = "a81d4f0b-56c2-4b9e-8d37-e1f09c6b2a58";

    @TestBean DownstreamRegistry downstreams;
    @Autowired JdbcClient jdbc;
    @Autowired AgentRegistry registry;
    @LocalServerPort int port;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "acme", "globex");
        TestPostgres.register(r);
    }

    static DownstreamRegistry downstreams() {
        var downstream = new StubDownstreamTransport((method, params) -> switch (method) {
            case "tools/list" -> StubDownstreamTransport.result(
                    "{\"tools\":[{\"name\":\"echo\",\"inputSchema\":{\"type\":\"object\"}}]}");
            default -> null;
        });
        DownstreamClient fs = new DownstreamClient("fs", downstream, Duration.ofSeconds(5));
        try {
            fs.connect();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return new DownstreamRegistry(List.of(fs));
    }

    @BeforeEach void empty() {
        jdbc.sql("delete from agent").update();
    }

    @AfterEach void close() {
        client.shutdownNow();
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private static String admin(String tenant, String sub) {
        return TestIdentity.builder(tenant, sub, "gateway-admin-cli").roles("gateway-admin").build();
    }

    private static String acmeAdmin() {
        return admin("acme", "acme-admin");
    }

    private HttpResponse<String> call(String method, String path, String token, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (token != null) b.header("Authorization", "Bearer " + token);
        if (body != null) b.header("Content-Type", "application/json");
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> register(String token, String clientId) throws Exception {
        return call("POST", "/admin/agents", token, MAPPER.writeValueAsString(
                java.util.Map.of("clientId", clientId, "displayName", "Display " + clientId, "ownerSub", ALICE_SUB)));
    }

    private static JsonNode json(HttpResponse<String> r) {
        return MAPPER.readTree(r.body());
    }

    private HttpResponse<String> mcp(String token, String session, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (session != null) b.header("Mcp-Session-Id", session);
        return client.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---- access -----------------------------------------------------------------------------------

    @Test void nonAdminTokenIs403() throws Exception {
        String plain = TestIdentity.token("acme", ALICE_SUB, "coding-agent"); // no gateway-admin role
        String otherRole = TestIdentity.builder("acme", ALICE_SUB, "x").roles("viewer").build();
        // The admin client without the role: the client alone is not enough either.
        String adminClientNoRole = TestIdentity.token("acme", ALICE_SUB, "gateway-admin-cli");
        for (String token : List.of(plain, otherRole, adminClientNoRole)) {
            assertThat(call("GET", "/admin/agents", token, null).statusCode()).isEqualTo(403);
            assertThat(register(token, "coding-agent").statusCode()).isEqualTo(403);
            assertThat(call("POST", "/admin/agents/coding-agent/revoke", token, null).statusCode()).isEqualTo(403);
        }
        assertThat(registry.list("acme")).isEmpty();
    }

    /**
     * Keycloak copies a user's realm roles into tokens for every client, so an admin who uses an agent
     * hands that agent a token with {@code gateway-admin} in it. Only tokens issued to an admin client
     * may administer: the same role via {@code coding-agent} is refused like a non-admin (403).
     */
    @Test void adminRoleViaAgentClientIs403() throws Exception {
        String viaAgent = TestIdentity.builder("acme", "acme-admin", "coding-agent").roles("gateway-admin").build();
        assertThat(call("GET", "/admin/agents", viaAgent, null).statusCode()).isEqualTo(403);
        assertThat(register(viaAgent, "coding-agent").statusCode()).isEqualTo(403);
        assertThat(registry.list("acme")).isEmpty();

        assertThat(register(acmeAdmin(), "coding-agent").statusCode()).isEqualTo(201);
        assertThat(call("GET", "/admin/agents/coding-agent", viaAgent, null).statusCode()).isEqualTo(403);
        assertThat(call("POST", "/admin/agents/coding-agent/revoke", viaAgent, null).statusCode()).isEqualTo(403);
        assertThat(registry.find("acme", "coding-agent").orElseThrow().status().name()).isEqualTo("ACTIVE");
    }

    /** Revocation holds: a revoked agent acting for an admin cannot reinstate itself. */
    @Test void revokedAgentCannotReinstateItself() throws Exception {
        assertThat(register(acmeAdmin(), "coding-agent").statusCode()).isEqualTo(201);
        assertThat(call("POST", "/admin/agents/coding-agent/revoke", acmeAdmin(), null).statusCode()).isEqualTo(200);

        String revokedAgentForAdmin =
                TestIdentity.builder("acme", "acme-admin", "coding-agent").roles("gateway-admin").build();
        assertThat(call("POST", "/admin/agents/coding-agent/reinstate", revokedAgentForAdmin, null).statusCode())
                .isEqualTo(403);
        assertThat(registry.find("acme", "coding-agent").orElseThrow().status().name()).isEqualTo("REVOKED");
        // And the agent itself stays refused on /mcp.
        assertThat(mcp(revokedAgentForAdmin, null, INITIALIZE).statusCode()).isEqualTo(403);
    }

    @Test void noTokenIs401() throws Exception {
        HttpResponse<String> r = call("GET", "/admin/agents", null, null);
        assertThat(r.statusCode()).isEqualTo(401);
        assertThat(r.headers().firstValue("WWW-Authenticate").orElse("")).startsWith("Bearer");
        assertThat(register(null, "coding-agent").statusCode()).isEqualTo(401);
        assertThat(call("GET", "/admin/agents", "not-a-token", null).statusCode()).isEqualTo(401);
    }

    // ---- lifecycle --------------------------------------------------------------------------------

    @Test void registerListGetRevokeReinstate() throws Exception {
        String token = acmeAdmin();

        HttpResponse<String> created = register(token, "coding-agent");
        assertThat(created.statusCode()).isEqualTo(201);
        JsonNode agent = json(created);
        assertThat(agent.get("tenantId").asString()).isEqualTo("acme");
        assertThat(agent.get("clientId").asString()).isEqualTo("coding-agent");
        assertThat(agent.get("displayName").asString()).isEqualTo("Display coding-agent");
        assertThat(agent.get("ownerSub").asString()).isEqualTo(ALICE_SUB);
        assertThat(agent.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(agent.get("updatedBy").asString()).isEqualTo("acme-admin");
        assertThat(java.time.Instant.parse(agent.get("createdAt").asString())).isNotNull();

        register(token, "another-agent");
        JsonNode list = json(call("GET", "/admin/agents", token, null));
        assertThat(list.size()).isEqualTo(2);
        assertThat(list.get(0).get("clientId").asString()).isEqualTo("another-agent");
        assertThat(list.get(1).get("clientId").asString()).isEqualTo("coding-agent");

        HttpResponse<String> got = call("GET", "/admin/agents/coding-agent", token, null);
        assertThat(got.statusCode()).isEqualTo(200);
        assertThat(json(got)).isEqualTo(agent);

        // A second admin of the same tenant revokes, then reinstates: updatedBy names them each time.
        String second = admin("acme", "second-admin");
        HttpResponse<String> revoked = call("POST", "/admin/agents/coding-agent/revoke", second, null);
        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(json(revoked).get("status").asString()).isEqualTo("REVOKED");
        assertThat(json(revoked).get("updatedBy").asString()).isEqualTo("second-admin");
        assertThat(json(call("GET", "/admin/agents/coding-agent", token, null)).get("status").asString())
                .isEqualTo("REVOKED");

        HttpResponse<String> reinstated = call("POST", "/admin/agents/coding-agent/reinstate", token, null);
        assertThat(reinstated.statusCode()).isEqualTo(200);
        assertThat(json(reinstated).get("status").asString()).isEqualTo("ACTIVE");
        assertThat(json(reinstated).get("updatedBy").asString()).isEqualTo("acme-admin");

        assertThat(call("GET", "/admin/agents/missing", token, null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/admin/agents/missing/revoke", token, null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/admin/agents/missing/reinstate", token, null).statusCode()).isEqualTo(404);
    }

    @Test void duplicateIs409() throws Exception {
        String token = acmeAdmin();
        assertThat(register(token, "coding-agent").statusCode()).isEqualTo(201);
        HttpResponse<String> again = call("POST", "/admin/agents", token,
                "{\"clientId\":\"coding-agent\",\"displayName\":\"Other\",\"ownerSub\":\"" + BOB_SUB + "\"}");
        assertThat(again.statusCode()).isEqualTo(409);
        assertThat(json(again).get("error").asString()).isEqualTo("agent_exists");
        assertThat(registry.find("acme", "coding-agent").orElseThrow().displayName()).isEqualTo("Display coding-agent");
    }

    @Test void blankOrOverlongFieldsAre400NotUnavailable() throws Exception {
        String token = acmeAdmin();
        String ok = "x";
        List<String> bodies = List.of(
                "{}",
                "{\"clientId\":\"\",\"displayName\":\"d\",\"ownerSub\":\"o\"}",
                "{\"clientId\":\"   \",\"displayName\":\"d\",\"ownerSub\":\"o\"}",
                "{\"clientId\":\"c\",\"displayName\":\"\",\"ownerSub\":\"o\"}",
                "{\"clientId\":\"c\",\"displayName\":\"d\"}",
                "{\"clientId\":\"c\",\"displayName\":\"d\",\"ownerSub\":null}",
                body("x".repeat(256), ok, ok),
                body("a/b", ok, ok),
                body("a;b", ok, ok),
                body("a%2Fb", ok, ok),
                body("a\\b", ok, ok),
                body(" lead", ok, ok),
                body("trail ", ok, ok),
                body("a\u0001b", ok, ok),
                body("a\nb", ok, ok),
                // '.' and '..' are path segments no URL can address (normalized away): letter or digit first.
                body(".", ok, ok),
                body("..", ok, ok),
                body(".hidden", ok, ok),
                body("-agent", ok, ok),
                body("_agent", ok, ok),
                body(":agent", ok, ok),
                body(ok, "x".repeat(201), ok),
                body(ok, ok, "x".repeat(256)));
        for (String body : bodies) {
            HttpResponse<String> r = call("POST", "/admin/agents", token, body);
            assertThat(r.statusCode()).as(body).isEqualTo(400);
        }
        assertThat(json(call("POST", "/admin/agents", token, "{}")).get("error").asString())
                .isEqualTo("invalid_request");
        // Malformed JSON and a missing body are client errors too.
        assertThat(call("POST", "/admin/agents", token, "{not json").statusCode()).isEqualTo(400);
        assertThat(call("POST", "/admin/agents", token, null).statusCode()).isBetween(400, 499);
        assertThat(registry.list("acme")).isEmpty();

        // The limits themselves are accepted.
        assertThat(call("POST", "/admin/agents", token, body("x".repeat(255), "d".repeat(200), "o".repeat(255)))
                .statusCode()).isEqualTo(201);
    }

    @Test void clientIdWithAllowedPunctuationCanBeRevoked() throws Exception {
        String token = acmeAdmin();
        assertThat(register(token, "my.agent_1:v2-x").statusCode()).isEqualTo(201);
        HttpResponse<String> r = call("POST", "/admin/agents/my.agent_1:v2-x/revoke", token, null);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json(r).get("status").asString()).isEqualTo("REVOKED");
    }

    private static String body(String clientId, String displayName, String ownerSub) {
        return MAPPER.writeValueAsString(
                java.util.Map.of("clientId", clientId, "displayName", displayName, "ownerSub", ownerSub));
    }

    // ---- tenant scoping (Review Focus 4) ----------------------------------------------------------

    @Test void adminOfAcmeCannotSeeOrChangeGlobexAgents() throws Exception {
        String acme = acmeAdmin();
        String globex = admin("globex", "globex-admin");
        assertThat(register(globex, "shared-id").statusCode()).isEqualTo(201);
        assertThat(register(globex, "globex-only").statusCode()).isEqualTo(201);
        assertThat(register(acme, "shared-id").statusCode()).isEqualTo(201); // same client id, other tenant: fine

        JsonNode acmeList = json(call("GET", "/admin/agents", acme, null));
        assertThat(acmeList.size()).isEqualTo(1);
        assertThat(acmeList.get(0).get("tenantId").asString()).isEqualTo("acme");

        assertThat(call("GET", "/admin/agents/globex-only", acme, null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/admin/agents/globex-only/revoke", acme, null).statusCode()).isEqualTo(404);
        assertThat(call("POST", "/admin/agents/globex-only/reinstate", acme, null).statusCode()).isEqualTo(404);
        assertThat(registry.find("globex", "globex-only").orElseThrow().status().name()).isEqualTo("ACTIVE");

        // Revoking the shared client id as acme leaves globex's agent of that id active.
        assertThat(call("POST", "/admin/agents/shared-id/revoke", acme, null).statusCode()).isEqualTo(200);
        assertThat(registry.find("acme", "shared-id").orElseThrow().status().name()).isEqualTo("REVOKED");
        JsonNode globexShared = json(call("GET", "/admin/agents/shared-id", globex, null));
        assertThat(globexShared.get("status").asString()).isEqualTo("ACTIVE");
        assertThat(globexShared.get("updatedBy").asString()).isEqualTo("globex-admin");
    }

    @Test void tenantCannotBeChosenInTheRequest() throws Exception {
        String acme = acmeAdmin();
        HttpResponse<String> r = call("POST", "/admin/agents", acme,
                "{\"tenantId\":\"globex\",\"clientId\":\"sneaky\",\"displayName\":\"d\",\"ownerSub\":\"o\"}");
        assertThat(r.statusCode()).isEqualTo(201);
        assertThat(registry.find("acme", "sneaky")).isPresent();
        assertThat(registry.find("globex", "sneaky")).isEmpty();
    }

    // ---- effect on /mcp ---------------------------------------------------------------------------

    @Test void revokeTakesEffectOnAgentsNextMcpRequest() throws Exception {
        String admin = acmeAdmin();
        assertThat(register(admin, "coding-agent").statusCode()).isEqualTo(201);
        String agentToken = TestIdentity.token("acme", ALICE_SUB, "coding-agent");

        HttpResponse<String> init = mcp(agentToken, null, INITIALIZE);
        assertThat(init.statusCode()).isEqualTo(200);
        String session = init.headers().firstValue("Mcp-Session-Id").orElseThrow();
        assertThat(mcp(agentToken, session, TOOLS_LIST).statusCode()).isEqualTo(200);

        assertThat(call("POST", "/admin/agents/coding-agent/revoke", admin, null).statusCode()).isEqualTo(200);

        HttpResponse<String> refused = mcp(agentToken, session, TOOLS_LIST);
        assertThat(refused.statusCode()).isEqualTo(403);
        assertThat(json(refused).get("error").get("code").asInt()).isEqualTo(-32005);

        assertThat(call("POST", "/admin/agents/coding-agent/reinstate", admin, null).statusCode()).isEqualTo(200);
        assertThat(mcp(agentToken, session, TOOLS_LIST).statusCode()).isEqualTo(200);
    }

    @Test void agentFilterDoesNotApplyToAdmin() throws Exception {
        // The admin's own client (azp gateway-admin-cli) is not a registered agent, yet may administer.
        assertThat(registry.find("acme", "gateway-admin-cli")).isEmpty();
        assertThat(call("GET", "/admin/agents", acmeAdmin(), null).statusCode()).isEqualTo(200);
    }
}
