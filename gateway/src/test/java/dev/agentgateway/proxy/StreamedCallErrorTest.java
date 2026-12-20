package dev.agentgateway.proxy;

import static dev.agentgateway.testsupport.StubDownstreamTransport.result;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.StubDownstreamTransport;
import dev.agentgateway.testsupport.TestIdentity;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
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

/**
 * A streamed tools/call whose downstream path throws an {@link Error} (not just a RuntimeException)
 * must still end the agent's SSE response, with -32001, instead of leaving it blocked forever.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
@DirtiesContext
@Timeout(30)
class StreamedCallErrorTest {
    /** No database in this test: the agent its tokens name is registered and ACTIVE. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry().active("test", "test-agent");
    }

    @TestBean DownstreamRegistry registry;
    @Autowired TestRestTemplate http;

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "test");
    }

    static DownstreamRegistry registry() {
        var transport = new StubDownstreamTransport((method, params) -> {
            if ("tools/list".equals(method)) return result("{\"tools\":[{\"name\":\"boom\",\"inputSchema\":{\"type\":\"object\"}}]}");
            if ("tools/call".equals(method)) throw new AssertionError("test-only Error from the downstream path");
            return null;
        });
        try {
            var client = new DownstreamClient("crm", transport, Duration.ofSeconds(5));
            client.connect();
            return new DownstreamRegistry(List.of(client));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private ResponseEntity<String> post(String session, String body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set(HttpHeaders.ACCEPT, "application/json, text/event-stream");
        if (session != null) h.set("Mcp-Session-Id", session);
        h.setBearerAuth(TestIdentity.token("test", "alice", "test-agent"));
        return http.exchange("/mcp", HttpMethod.POST, new HttpEntity<>(body, h), String.class);
    }

    @Test void anErrorFromTheDownstreamPathStillEndsTheStreamWithMinus32001() {
        String session = post(null, """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",
                 "capabilities":{},"clientInfo":{"name":"t","version":"1"}}}""").getHeaders().getFirst("Mcp-Session-Id");
        ResponseEntity<String> r = post(session, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":"
                + "{\"name\":\"crm.boom\",\"arguments\":{},\"_meta\":{\"progressToken\":\"p1\"}}}");
        assertThat(r.getStatusCode().value()).isEqualTo(200);
        assertThat(r.getHeaders().getContentType().toString()).startsWith("text/event-stream");
        assertThat(r.getBody()).contains("\"id\":7").contains("-32001");
    }
}
