package dev.agentgateway.registry;

import java.util.List;
import java.util.Optional;

/**
 * The agents each tenant has registered. Keyed by (tenant, client id): the same client id in two
 * tenants is two unrelated agents. Every method throws {@link RegistryUnavailableException} when the
 * store cannot answer, so callers fail closed rather than mistake an outage for "not registered".
 */
public interface AgentRegistry {
    Optional<Agent> find(String tenantId, String clientId);

    /** The tenant's agents, ordered by client id. */
    List<Agent> list(String tenantId);

    /** Registers an ACTIVE agent; throws {@link AgentExistsException} if (tenant, client id) is taken. */
    Agent register(String tenantId, String clientId, String displayName, String ownerSub, String adminSub);

    /**
     * Sets the status and returns the agent, or empty if it is not registered. Idempotent: setting the
     * status it already has changes nothing, so {@code updatedBy} keeps naming who made the last change.
     */
    Optional<Agent> setStatus(String tenantId, String clientId, AgentStatus status, String adminSub);
}
