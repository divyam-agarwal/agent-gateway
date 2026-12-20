package dev.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.mockcrm.MockCrmApplication;
import dev.agentgateway.proxy.ToolCatalog;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.TestIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;

@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class GatewayApplicationTest {
  /** No database in this test: the agent its tokens name is registered and ACTIVE. */
  @TestBean AgentRegistry agents;

  static AgentRegistry agents() {
    return new InMemoryAgentRegistry().active("test", "test-agent");
  }

  @Autowired TestRestTemplate http;
  @Value("${spring.threads.virtual.enabled}") boolean virtualThreads;
  @Autowired DownstreamRegistry registry;
  @Autowired ToolCatalog catalog;
  @Autowired ApplicationContext context;

  @DynamicPropertySource static void identity(DynamicPropertyRegistry r) {
    TestIdentity.register(r, "test");
  }

  /** Health is one of the two unauthenticated paths: no token sent. */
  @Test void healthIsUp() {
    assertThat(http.getForObject("/actuator/health", String.class)).contains("\"status\":\"UP\"");
  }

  @Test void virtualThreadsEnabled() { assertThat(virtualThreads).isTrue(); }

  @Test void testProfileConfiguresNoDownstreams() {
    assertThat(registry.all()).isEmpty();
    assertThat(catalog.namespacedTools()).isEmpty();
  }

  /** The mock CRM is on the test classpath under the same base package; it must not be scanned in. */
  @Test void mockCrmIsNotPartOfTheGateway() {
    assertThat(context.getBeanNamesForType(MockCrmApplication.class)).isEmpty();
    assertThat(context.containsBean("mcpServlet")).isFalse();
  }
}
