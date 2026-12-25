package dev.agentgateway.identity;

import static org.assertj.core.api.Assertions.assertThat;

import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.TestIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.server.resource.authentication.BearerTokenAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

/**
 * {@code gateway.resource-id}/{@code gateway.tenants}/{@code gateway.admin-clients} bind next to
 * {@code gateway.downstreams}.
 */
@SpringBootTest
@ActiveProfiles("test")
class IdentityPropertiesBindingTest {
    /** The registry is not under test here; the application needs one to start. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry();
    }

    @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "acme", "globex");
        r.add("gateway.admin-clients[0]", () -> "gateway-admin-cli");
        r.add("gateway.admin-clients[1]", () -> "ops-console");
    }

    @Autowired IdentityProperties properties;
    @Autowired TenantJwtDecoders decoders;
    @Autowired DownstreamRegistry downstreams;

    @Test void tenantsAndResourceIdBindFromConfiguration() {
        assertThat(properties.resourceId()).isEqualTo(TestIdentity.RESOURCE_ID);
        assertThat(properties.tenants()).containsExactly(TestIdentity.tenant("acme"), TestIdentity.tenant("globex"));
        assertThat(properties.adminClients()).containsExactly("gateway-admin-cli", "ops-console");
        assertThat(downstreams.all()).isEmpty();
    }

    @Test void configuredTenantAuthenticatesItsTokens() {
        var auth = decoders.resolve(TestIdentity.issuer("globex"))
                .authenticate(new BearerTokenAuthenticationToken(TestIdentity.token("globex", "carol", "coding-agent")));
        assertThat(((CallerAuthentication) auth).caller()).isEqualTo(new CallerIdentity("globex", "carol", "coding-agent"));
    }
}
