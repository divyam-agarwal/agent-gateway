package dev.agentgateway.identity;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

/**
 * TEMPORARY (M2 Task 1 only): the resource-server starter switches Spring Security on for the whole
 * app, and its default chain would demand HTTP Basic credentials on every request. Until Task 2
 * replaces this with the real {@code /mcp} bearer-token chain, every request is permitted, so the
 * gateway behaves exactly as in M1. Not to be released in this state.
 */
@Configuration
@EnableConfigurationProperties(IdentityProperties.class)
public class SecurityConfig {

    @Bean
    SecurityFilterChain temporaryPermitAll(HttpSecurity http) throws Exception {
        return http
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(csrf -> csrf.disable())
                .build();
    }
}
