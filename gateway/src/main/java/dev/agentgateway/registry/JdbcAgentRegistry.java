package dev.agentgateway.registry;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * {@link AgentRegistry} on the {@code agent} table ({@code V1__agent_registry.sql}). No cache: every
 * lookup is one primary-key read, so a revocation is in force for the very next request. Timestamps
 * are the database's {@code now()}. Any data-access failure becomes {@link RegistryUnavailableException}.
 */
public class JdbcAgentRegistry implements AgentRegistry {
    private static final String COLUMNS =
            "tenant_id, client_id, display_name, owner_sub, status, created_at, updated_at, updated_by";

    private final JdbcClient jdbc;

    public JdbcAgentRegistry(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public Optional<Agent> find(String tenantId, String clientId) {
        return guarded(() -> jdbc.sql("select " + COLUMNS + " from agent where tenant_id = :tenant and client_id = :client")
                .param("tenant", tenantId)
                .param("client", clientId)
                .query(JdbcAgentRegistry::toAgent)
                .optional());
    }

    @Override
    public List<Agent> list(String tenantId) {
        return guarded(() -> jdbc.sql("select " + COLUMNS + " from agent where tenant_id = :tenant order by client_id")
                .param("tenant", tenantId)
                .query(JdbcAgentRegistry::toAgent)
                .list());
    }

    @Override
    public Agent register(String tenantId, String clientId, String displayName, String ownerSub, String adminSub) {
        // ON CONFLICT DO NOTHING: an existing agent is reported, never overwritten, without relying on
        // parsing a constraint-violation error.
        Optional<Agent> created = guarded(() -> jdbc.sql("""
                        insert into agent (%s)
                        values (:tenant, :client, :displayName, :owner, 'ACTIVE', now(), now(), :admin)
                        on conflict (tenant_id, client_id) do nothing
                        returning %s""".formatted(COLUMNS, COLUMNS))
                .param("tenant", tenantId)
                .param("client", clientId)
                .param("displayName", displayName)
                .param("owner", ownerSub)
                .param("admin", adminSub)
                .query(JdbcAgentRegistry::toAgent)
                .optional());
        return created.orElseThrow(() -> new AgentExistsException(tenantId, clientId));
    }

    @Override
    public Optional<Agent> setStatus(String tenantId, String clientId, AgentStatus status, String adminSub) {
        // Change the row only if its status differs (idempotent). When nothing changed — already in
        // that status, or absent — read the row in a separate statement. Under READ COMMITTED a
        // concurrent identical call may have committed while this UPDATE waited for its row lock; a
        // fallback SELECT inside the same statement would still see the snapshot from before that
        // commit and report the old status, whereas a new statement sees the committed row.
        Optional<Agent> changed = guarded(() -> jdbc.sql("""
                        update agent set status = :status, updated_at = now(), updated_by = :admin
                        where tenant_id = :tenant and client_id = :client and status <> :status
                        returning %s""".formatted(COLUMNS))
                .param("status", status.name())
                .param("admin", adminSub)
                .param("tenant", tenantId)
                .param("client", clientId)
                .query(JdbcAgentRegistry::toAgent)
                .optional());
        return changed.isPresent() ? changed : find(tenantId, clientId);
    }

    private static <T> T guarded(Supplier<T> operation) {
        try {
            return operation.get();
        } catch (DataAccessException e) {
            throw new RegistryUnavailableException("agent registry unavailable", e);
        }
    }

    private static Agent toAgent(ResultSet rs, int row) throws SQLException {
        return new Agent(
                rs.getString("tenant_id"),
                rs.getString("client_id"),
                rs.getString("display_name"),
                rs.getString("owner_sub"),
                AgentStatus.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant(),
                rs.getString("updated_by"));
    }
}
