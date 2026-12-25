package dev.agentgateway.identity;

import dev.agentgateway.downstream.DownstreamProperties;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Inbound identity configuration under {@code gateway}: the resource identifier tokens must be
 * issued for, the tenant allow-list, and the OAuth clients ({@code azp}) whose tokens may use the
 * admin API. Validated on construction, so bad config fails startup.
 *
 * <p>Each tenant is one Keycloak realm. Its {@code issuer} must equal a token's {@code iss} exactly;
 * its keys are fetched only from the configured {@code jwks-uri}, never from anything named in a
 * token, so a token cannot steer the gateway to an attacker's key set (or to an internal URL).
 *
 * <p>{@code admin-clients} (default {@value #DEFAULT_ADMIN_CLIENT}) applies to every tenant:
 * {@code /admin/**} needs the {@code gateway-admin} role <em>and</em> a token issued to one of these
 * clients. The role alone is not enough, because Keycloak puts a user's realm roles into tokens issued
 * to any client (ADR-0006): an agent acting for an admin would otherwise be an admin. Empty: no token
 * may use the admin API.
 */
@ConfigurationProperties("gateway")
public record IdentityProperties(URI resourceId, List<Tenant> tenants, List<String> adminClients) {
    public static final String DEFAULT_ADMIN_CLIENT = "gateway-admin-cli";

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
        if (adminClients == null) {
            adminClients = List.of(DEFAULT_ADMIN_CLIENT);
        } else {
            for (String client : adminClients) {
                if (client == null || client.isBlank()) {
                    throw new IllegalArgumentException("gateway.admin-clients entries must not be blank");
                }
            }
            adminClients = List.copyOf(adminClients);
        }
        Set<String> ids = new HashSet<>();
        Set<String> issuers = new HashSet<>();
        for (Tenant t : tenants) {
            if (!ids.add(t.id())) throw new IllegalArgumentException("duplicate tenant id: " + t.id());
            if (!issuers.add(t.issuer())) throw new IllegalArgumentException("duplicate tenant issuer: " + t.issuer());
        }
    }
}
