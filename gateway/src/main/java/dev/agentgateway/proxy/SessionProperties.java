package dev.agentgateway.proxy;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code gateway.sessions}: {@code per-principal-max} is how many live MCP sessions one principal
 * (tenant, user, agent) may hold at once (default {@value #DEFAULT_PER_PRINCIPAL_MAX}). Validated on
 * construction, so a bad value fails startup rather than disabling the cap.
 */
@ConfigurationProperties("gateway.sessions")
public record SessionProperties(Integer perPrincipalMax) {
    public static final int DEFAULT_PER_PRINCIPAL_MAX = 10;

    public SessionProperties {
        perPrincipalMax = perPrincipalMax == null ? DEFAULT_PER_PRINCIPAL_MAX : perPrincipalMax;
        if (perPrincipalMax < 1) {
            throw new IllegalArgumentException("gateway.sessions.per-principal-max must be at least 1");
        }
    }
}
