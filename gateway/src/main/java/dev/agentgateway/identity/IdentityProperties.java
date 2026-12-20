package dev.agentgateway.identity;

import dev.agentgateway.downstream.DownstreamProperties;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Inbound identity configuration under {@code gateway}: the resource identifier tokens must be
 * issued for, and the tenant allow-list. Validated on construction, so bad config fails startup.
 *
 * <p>Each tenant is one Keycloak realm. Its {@code issuer} must equal a token's {@code iss} exactly;
 * its keys are fetched only from the configured {@code jwks-uri}, never from anything named in a
 * token, so a token cannot steer the gateway to an attacker's key set (or to an internal URL).
 */
@ConfigurationProperties("gateway")
public record IdentityProperties(URI resourceId, List<Tenant> tenants) {

    public record Tenant(String id, String issuer, URI jwksUri) {
        public Tenant {
            if (id == null || !DownstreamProperties.SERVER_ID.matcher(id).matches()) {
                throw new IllegalArgumentException(
                        "tenant id \"" + id + "\" must match " + DownstreamProperties.SERVER_ID.pattern());
            }
            if (issuer == null || issuer.isBlank()) {
                throw new IllegalArgumentException("tenant " + id + ": issuer is required");
            }
            if (jwksUri == null || !jwksUri.isAbsolute()) {
                throw new IllegalArgumentException("tenant " + id + ": jwks-uri is required and must be absolute");
            }
        }
    }

    public IdentityProperties {
        if (resourceId == null || !resourceId.isAbsolute()) {
            throw new IllegalArgumentException("gateway.resource-id is required and must be an absolute URI");
        }
        tenants = tenants == null ? List.of() : List.copyOf(tenants);
        Set<String> ids = new HashSet<>();
        Set<String> issuers = new HashSet<>();
        for (Tenant t : tenants) {
            if (!ids.add(t.id())) throw new IllegalArgumentException("duplicate tenant id: " + t.id());
            if (!issuers.add(t.issuer())) throw new IllegalArgumentException("duplicate tenant issuer: " + t.issuer());
        }
    }
}
