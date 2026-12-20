package dev.agentgateway.registry;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * The Postgres registry, when a datasource is configured ({@code spring.datasource.url}). There is
 * deliberately no fallback: without an {@link AgentRegistry} bean the security configuration cannot
 * be built and the application does not start, rather than serving {@code /mcp} with no agent check.
 */
@Configuration
public class RegistryConfig {
    @Bean
    @ConditionalOnProperty("spring.datasource.url")
    AgentRegistry agentRegistry(JdbcClient jdbc) {
        return new JdbcAgentRegistry(jdbc);
    }
}
