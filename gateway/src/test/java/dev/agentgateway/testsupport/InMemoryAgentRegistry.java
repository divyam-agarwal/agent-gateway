package dev.agentgateway.testsupport;

import dev.agentgateway.registry.Agent;
import dev.agentgateway.registry.AgentExistsException;
import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.registry.AgentStatus;
import dev.agentgateway.registry.RegistryUnavailableException;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link AgentRegistry} in memory, for Spring tests that do not need Postgres. Same contract as
 * {@code JdbcAgentRegistry}; {@link #failing} makes every call throw
 * {@link RegistryUnavailableException}, as a lost database does. Counts {@link #find} calls so tests
 * can see on which dispatches the per-request check ran.
 */
public final class InMemoryAgentRegistry implements AgentRegistry {
    private record Key(String tenantId, String clientId) {}

    private final Map<Key, Agent> agents = new ConcurrentHashMap<>();
    private final AtomicInteger lookups = new AtomicInteger();
    private volatile boolean failing;

    /** Registers {@code clientId} in {@code tenantId} as ACTIVE. */
    public InMemoryAgentRegistry active(String tenantId, String clientId) {
        register(tenantId, clientId, clientId, "owner", "test-admin");
        return this;
    }

    public void failing(boolean failing) {
        this.failing = failing;
    }

    public int lookups() {
        return lookups.get();
    }

    private void check() {
        if (failing) throw new RegistryUnavailableException("registry down (test)", null);
    }

    @Override
    public Optional<Agent> find(String tenantId, String clientId) {
        lookups.incrementAndGet();
        check();
        return Optional.ofNullable(agents.get(new Key(tenantId, clientId)));
    }

    @Override
    public List<Agent> list(String tenantId) {
        check();
        return agents.values().stream()
                .filter(a -> a.tenantId().equals(tenantId))
                .sorted(Comparator.comparing(Agent::clientId))
                .toList();
    }

    @Override
    public Agent register(String tenantId, String clientId, String displayName, String ownerSub, String adminSub) {
        check();
        Instant now = Instant.now();
        Agent agent = new Agent(tenantId, clientId, displayName, ownerSub, AgentStatus.ACTIVE, now, now, adminSub);
        if (agents.putIfAbsent(new Key(tenantId, clientId), agent) != null) {
            throw new AgentExistsException(tenantId, clientId);
        }
        return agent;
    }

    @Override
    public Optional<Agent> setStatus(String tenantId, String clientId, AgentStatus status, String adminSub) {
        check();
        // Idempotent: setting the current status again changes nothing (updatedBy keeps the last change).
        return Optional.ofNullable(agents.computeIfPresent(new Key(tenantId, clientId), (k, a) -> a.status() == status
                ? a
                : new Agent(a.tenantId(), a.clientId(), a.displayName(), a.ownerSub(), status, a.createdAt(),
                        Instant.now(), adminSub)));
    }
}
