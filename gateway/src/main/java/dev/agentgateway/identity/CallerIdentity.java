package dev.agentgateway.identity;

/**
 * Who is calling: the tenant (Keycloak realm, from {@code iss}), the user ({@code sub}) and the
 * agent (the OAuth client the token was issued to, {@code azp}). This, not the token, is what the
 * rest of the gateway sees. None of the three is secret, so {@link #toString()} prints them all.
 */
public record CallerIdentity(String tenantId, String userSub, String agentClientId) {}
