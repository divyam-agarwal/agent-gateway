package dev.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.mockcrm.MockCrmApplication;
import dev.agentgateway.proxy.ToolCatalog;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
@ActiveProfiles("test")
class GatewayApplicationTest {
  @Autowired TestRestTemplate http;
  @Value("${spring.threads.virtual.enabled}") boolean virtualThreads;
  @Autowired DownstreamRegistry registry;
  @Autowired ToolCatalog catalog;
  @Autowired ApplicationContext context;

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
