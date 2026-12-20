package dev.agentgateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.resttestclient.TestRestTemplate;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureTestRestTemplate;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(webEnvironment = RANDOM_PORT)
@AutoConfigureTestRestTemplate
class GatewayApplicationTest {
  @Autowired TestRestTemplate http;
  @Value("${spring.threads.virtual.enabled}") boolean virtualThreads;

  @Test void healthIsUp() {
    assertThat(http.getForObject("/actuator/health", String.class)).contains("\"status\":\"UP\"");
  }

  @Test void virtualThreadsEnabled() { assertThat(virtualThreads).isTrue(); }
}
