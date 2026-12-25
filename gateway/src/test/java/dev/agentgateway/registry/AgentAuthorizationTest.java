package dev.agentgateway.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.identity.CallerAuthentication;
import dev.agentgateway.identity.CallerIdentity;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.StubDownstreamTransport;
import dev.agentgateway.testsupport.TestIdentity;
import jakarta.servlet.DispatcherType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The per-request agent check on {@code /mcp} (and every other API path but {@code /admin/**}): after the token is validated, (tenant, {@code azp})
 * must be a registered, ACTIVE agent, on every method and on the async re-dispatch, or the request is
 * refused before the controller runs (so nothing reaches a downstream).
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
@Timeout(60)
class AgentAuthorizationTest {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
             "capabilities":{},"clientInfo":{"name":"test-agent","version":"1"}}}""";
    private static final String TOOLS_LIST = "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}";
    private static final String TOOLS_CALL =
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"fs.echo\",\"arguments\":{}}}";

    private static StubDownstreamTransport downstream;

    @TestBean AgentRegistry agents;
    @TestBean DownstreamRegistry downstreams;
    @LocalServerPort int port;

    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "acme", "globex");
    }

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry()
                .active("acme", "coding-agent")
                .active("globex", "globex-agent");
    }

    static DownstreamRegistry downstreams() {
        downstream = new StubDownstreamTransport((method, params) -> switch (method) {
            case "tools/list" -> StubDownstreamTransport.result(
                    "{\"tools\":[{\"name\":\"echo\",\"inputSchema\":{\"type\":\"object\"}}]}");
            case "tools/call" -> StubDownstreamTransport.result("{\"content\":[{\"type\":\"text\",\"text\":\"echoed\"}]}");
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

    @AfterEach void reset() {
        registry().failing(false);
        client.shutdownNow();
        SecurityContextHolder.clearContext();
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private InMemoryAgentRegistry registry() {
        return (InMemoryAgentRegistry) agents;
    }

    private static String token(String tenant, String agent) {
        return TestIdentity.token(tenant, "alice", agent);
    }

    private HttpRequest.Builder mcp(String token, String session) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("Authorization", "Bearer " + token);
        if (session != null) b.header("Mcp-Session-Id", session);
        return b;
    }

    private HttpResponse<String> send(HttpRequest request) throws Exception {
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String token, String session, String body) throws Exception {
        return send(mcp(token, session).POST(HttpRequest.BodyPublishers.ofString(body)).build());
    }

    private String initialize(String token) throws Exception {
        HttpResponse<String> r = post(token, null, INITIALIZE);
        assertThat(r.statusCode()).isEqualTo(200);
        return r.headers().firstValue("Mcp-Session-Id").orElseThrow();
    }

    private long toolCallsForwarded() {
        return downstream.sent.stream().filter("tools/call"::equals).count();
    }

    /** 403, JSON-RPC {@code -32005} with a null id, and no token challenge (it is not a token problem). */
    private static void assertAgentRefused(HttpResponse<String> r) {
        assertThat(r.statusCode()).isEqualTo(403);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("application/json");
        assertThat(r.headers().firstValue("WWW-Authenticate")).isEmpty();
        assertThat(r.headers().firstValue("Mcp-Session-Id")).isEmpty();
        JsonNode body = MAPPER.readTree(r.body());
        assertThat(body.get("jsonrpc").asString()).isEqualTo("2.0");
        assertThat(body.get("id").isNull()).isTrue();
        assertThat(body.get("error").get("code").asInt()).isEqualTo(-32005);
        assertThat(body.get("error").get("message").asString()).isEqualTo("Agent not authorized");
    }

    // ---- per-request check ------------------------------------------------------------------------

    @Test void registeredActiveAgentPasses() throws Exception {
        int before = registry().lookups();
        String session = initialize(token("acme", "coding-agent"));
        HttpResponse<String> list = post(token("acme", "coding-agent"), session, TOOLS_LIST);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains("fs.echo");
        HttpResponse<String> call = post(token("acme", "coding-agent"), session, TOOLS_CALL);
        assertThat(call.statusCode()).isEqualTo(200);
        assertThat(call.body()).contains("echoed");
        assertThat(registry().lookups() - before).isEqualTo(3); // one read per request, no cache
        // The other tenant's registered agent passes too.
        assertThat(post(token("globex", "globex-agent"), null, INITIALIZE).statusCode()).isEqualTo(200);
    }

    @Test void unregisteredAgentIs403WithMinus32005AndNothingForwarded(CapturedOutput output) throws Exception {
        assertAgentRefused(post(token("acme", "stranger-agent"), null, INITIALIZE));

        // Even with a live session (created by a registered agent), an unregistered one gets nothing.
        String session = initialize(token("acme", "coding-agent"));
        long forwarded = toolCallsForwarded();
        assertAgentRefused(post(token("acme", "stranger-agent"), session, TOOLS_CALL));
        assertThat(toolCallsForwarded()).isEqualTo(forwarded);

        assertThat(output.getAll())
                .contains("INFO")
                .contains("agent not authorized: CallerIdentity[tenantId=acme, userSub=alice, agentClientId=stranger-agent]");
    }

    @Test void revokedAgentIs403OnNextRequest() throws Exception {
        registry().active("acme", "revocable-agent");
        String token = token("acme", "revocable-agent");
        String session = initialize(token);
        assertThat(post(token, session, TOOLS_LIST).statusCode()).isEqualTo(200);

        agents.setStatus("acme", "revocable-agent", AgentStatus.REVOKED, "admin");

        long forwarded = toolCallsForwarded();
        assertAgentRefused(post(token, session, TOOLS_LIST));
        assertAgentRefused(post(token, session, TOOLS_CALL));
        assertThat(toolCallsForwarded()).isEqualTo(forwarded);

        // Reinstated: allowed again on the very next request (no cache either way).
        agents.setStatus("acme", "revocable-agent", AgentStatus.ACTIVE, "admin");
        assertThat(post(token, session, TOOLS_LIST).statusCode()).isEqualTo(200);
    }

    @Test void agentRegisteredInOtherTenantIs403() throws Exception {
        // coding-agent is registered in acme only; the same client id from globex is a different agent.
        assertAgentRefused(post(token("globex", "coding-agent"), null, INITIALIZE));
        // And globex's agent is unknown to acme.
        assertAgentRefused(post(token("acme", "globex-agent"), null, INITIALIZE));
    }

    @Test void registryFailureIs503AndNothingForwarded(CapturedOutput output) throws Exception {
        String session = initialize(token("acme", "coding-agent"));
        long forwarded = toolCallsForwarded();
        registry().failing(true);

        HttpResponse<String> r = post(token("acme", "coding-agent"), session, TOOLS_CALL);

        assertThat(r.statusCode()).isEqualTo(503);
        assertThat(r.headers().firstValue("WWW-Authenticate")).isEmpty();
        JsonNode body = MAPPER.readTree(r.body());
        assertThat(body.get("id").isNull()).isTrue();
        assertThat(body.get("error").get("code").asInt()).isEqualTo(-32001);
        assertThat(body.get("error").get("message").asString()).isEqualTo("Agent registry unavailable");
        assertThat(toolCallsForwarded()).isEqualTo(forwarded);
        assertThat(output.getAll()).contains("WARN").contains("agent registry unavailable");
        // A new session cannot be created either.
        assertThat(post(token("acme", "coding-agent"), null, INITIALIZE).statusCode()).isEqualTo(503);
    }

    @Test void getStreamAndDeleteAreCheckedToo() throws Exception {
        String session = initialize(token("acme", "coding-agent"));
        String stranger = token("acme", "stranger-agent");

        HttpResponse<String> get = send(mcp(stranger, session).header("Accept", "text/event-stream").GET().build());
        assertAgentRefused(get);
        assertThat(get.headers().firstValue("Content-Type").orElse("")).doesNotContain("event-stream");

        assertAgentRefused(send(mcp(stranger, session).DELETE().build()));
        // The refused DELETE did not end the session.
        assertThat(post(token("acme", "coding-agent"), session, TOOLS_LIST).statusCode()).isEqualTo(200);
    }

    // ---- async dispatch (carried from the Task 2 review) --------------------------------------------

    /**
     * A streamed {@code tools/call} is written on the request thread (no async dispatch), so the agent
     * is checked exactly once; it completes as an event stream with the result.
     */
    @Test void streamedToolCallCompletesWithOneCheck() throws Exception {
        String token = token("acme", "coding-agent");
        String session = initialize(token);
        int before = registry().lookups();

        HttpResponse<String> r = post(token, session, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"fs.echo\",\"arguments\":{},\"_meta\":{\"progressToken\":\"p1\"}}}");

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        assertThat(r.body()).contains("\"id\":4").contains("echoed");
        assertThat(registry().lookups() - before).isEqualTo(1);
    }

    /**
     * The SSE {@code GET} is answered asynchronously: when its stream ends (here: the session is
     * deleted) the container re-dispatches the request (ASYNC). The agent check runs there too and
     * passes, so the stream ends cleanly with 200, no 401/403 and no refusal logged.
     */
    @Test void sseGetIsCheckedOnRequestAndAsyncRedispatchAndEndsCleanly(CapturedOutput output) throws Exception {
        String token = token("acme", "coding-agent");
        String session = initialize(token);
        int before = registry().lookups();

        CompletableFuture<HttpResponse<String>> stream = client.sendAsync(
                mcp(token, session).header("Accept", "text/event-stream").GET().build(),
                HttpResponse.BodyHandlers.ofString());
        // Wait until the stream is open (its request was checked) before ending the session.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (registry().lookups() - before < 1 && System.nanoTime() < deadline) Thread.sleep(10);
        Thread.sleep(200); // let the controller register the emitter

        HttpResponse<String> delete = send(mcp(token, session).DELETE().build());
        assertThat(delete.statusCode()).isEqualTo(204);

        HttpResponse<String> get = stream.get(10, TimeUnit.SECONDS);
        assertThat(get.statusCode()).isEqualTo(200);
        assertThat(get.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
        // GET (request dispatch) + DELETE + GET (async re-dispatch when the stream completed).
        assertThat(registry().lookups() - before).isEqualTo(3);
        assertThat(output.getAll()).doesNotContain("agent not authorized").doesNotContain("401 for");
    }

    /** Ruling: never write into a response that is already committed (e.g. an open event stream). */
    @Test void refusalOnACommittedResponseWritesNothing(CapturedOutput output) throws Exception {
        AgentAuthorizationFilter filter = new AgentAuthorizationFilter(agents);
        SecurityContextHolder.getContext().setAuthentication(
                new CallerAuthentication(new CallerIdentity("acme", "alice", "stranger-agent"), List.of()));

        MockHttpServletRequest asyncDispatch = new MockHttpServletRequest("GET", "/mcp");
        asyncDispatch.setDispatcherType(DispatcherType.ASYNC);
        MockHttpServletResponse committed = new MockHttpServletResponse();
        committed.setContentType("text/event-stream");
        committed.getWriter().write("event: message\n");
        committed.setCommitted(true);
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(asyncDispatch, committed, chain);

        assertThat(chain.getRequest()).isNull(); // refused: not passed on
        assertThat(committed.getStatus()).isEqualTo(200);
        assertThat(committed.getContentAsString()).isEqualTo("event: message\n");
        assertThat(output.getAll()).contains("response already committed");

        // Not committed: the same async dispatch is refused normally, proving the filter runs on ASYNC.
        MockHttpServletRequest again = new MockHttpServletRequest("GET", "/mcp");
        again.setDispatcherType(DispatcherType.ASYNC);
        MockHttpServletResponse fresh = new MockHttpServletResponse();
        filter.doFilter(again, fresh, new MockFilterChain());
        assertThat(fresh.getStatus()).isEqualTo(403);
        assertThat(fresh.getContentAsString()).contains("-32005");
    }

    @Test void adminPathsAreNotChecked() throws Exception {
        AgentAuthorizationFilter filter = new AgentAuthorizationFilter(agents);
        SecurityContextHolder.getContext().setAuthentication(
                new CallerAuthentication(new CallerIdentity("acme", "alice", "stranger-agent"), List.of()));
        for (String path : List.of("/admin", "/admin/agents", "/admin/agents/x/revoke")) {
            MockFilterChain chain = new MockFilterChain();
            filter.doFilter(new MockHttpServletRequest("GET", path), new MockHttpServletResponse(), chain);
            assertThat(chain.getRequest()).as(path).isNotNull();
        }
    }

    /**
     * Deny-list: every API-chain path but {@code /admin/**} is checked, so a handler mapped outside
     * {@code /mcp} cannot skip the agent check. An unregistered agent is refused by the filter (403
     * -32005) before dispatch; a registered one reaches the dispatcher and gets its 404.
     */
    @Test void pathsOutsideMcpAreCheckedToo() throws Exception {
        for (String path : List.of("/not-mapped", "/mcp/extra", "/api/v1/tools", "/administrator")) {
            URI uri = URI.create("http://localhost:" + port + path);
            HttpResponse<String> stranger = send(HttpRequest.newBuilder(uri)
                    .header("Authorization", "Bearer " + token("acme", "stranger-agent")).GET().build());
            assertThat(stranger.statusCode()).as(path).isEqualTo(403);
            assertAgentRefused(stranger);

            HttpResponse<String> registered = send(HttpRequest.newBuilder(uri)
                    .header("Authorization", "Bearer " + token("acme", "coding-agent")).GET().build());
            assertThat(registered.statusCode()).as(path).isEqualTo(404);
        }
    }
}
