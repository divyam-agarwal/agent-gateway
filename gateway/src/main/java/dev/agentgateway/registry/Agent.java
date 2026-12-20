package dev.agentgateway.registry;

import java.time.Instant;

/**
 * A registered agent: an OAuth client ({@code azp}) of one tenant, allowed to call the gateway while
 * {@link AgentStatus#ACTIVE}. {@code updatedBy} is the {@code sub} of the admin who made the last
 * change (registration included). Agents are never deleted, so their history stays for audit.
 */
public record Agent(String tenantId, String clientId, String displayName, String ownerSub, AgentStatus status,
        Instant createdAt, Instant updatedAt, String updatedBy) {}
