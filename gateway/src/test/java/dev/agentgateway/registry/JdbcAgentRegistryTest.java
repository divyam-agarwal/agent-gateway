package dev.agentgateway.registry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.agentgateway.testsupport.TestIdentity;
import dev.agentgateway.testsupport.TestPostgres;
import java.net.ServerSocket;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The Postgres registry as the application wires it: Flyway applies {@code V1__agent_registry.sql}
 * to a real {@code postgres:18}, and {@link AgentRegistry} is the {@link JdbcAgentRegistry} from
 * {@link RegistryConfig}.
 */
@SpringBootTest
@ActiveProfiles("pgtest")
class JdbcAgentRegistryTest {
    /** Owners are users' {@code sub} values (Keycloak: UUIDs), never usernames (spec §6.1). */
    private static final String ALICE_SUB = "3f2a9c1e-7b4d-4e8a-9f61-2c5d8b0a4e17";
    private static final String BOB_SUB = "a81d4f0b-56c2-4b9e-8d37-e1f09c6b2a58";

    @DynamicPropertySource static void properties(DynamicPropertyRegistry r) {
        TestIdentity.register(r, "acme", "globex");
        TestPostgres.register(r);
    }

    @Autowired AgentRegistry registry;
    @Autowired JdbcClient jdbc;
    @Autowired javax.sql.DataSource dataSource;

    @BeforeEach void empty() {
        jdbc.sql("delete from agent").update();
    }

    @Test void wiredRegistryIsJdbc() {
        assertThat(registry).isInstanceOf(JdbcAgentRegistry.class);
    }

    @Test void registerThenFind() {
        Agent created = registry.register("acme", "coding-agent", "Coding agent", ALICE_SUB, "admin");
        assertThat(created.status()).isEqualTo(AgentStatus.ACTIVE);
        assertThat(created.updatedBy()).isEqualTo("admin");
        assertThat(created.createdAt()).isEqualTo(created.updatedAt());

        Agent found = registry.find("acme", "coding-agent").orElseThrow();
        assertThat(found).isEqualTo(created);
        assertThat(found.displayName()).isEqualTo("Coding agent");
        assertThat(found.ownerSub()).isEqualTo(ALICE_SUB);
        assertThat(registry.find("acme", "other-agent")).isEmpty();
    }

    @Test void registerTwiceThrowsAgentExists() {
        registry.register("acme", "coding-agent", "Coding agent", ALICE_SUB, "admin");
        assertThatThrownBy(() -> registry.register("acme", "coding-agent", "Again", BOB_SUB, "admin2"))
                .isInstanceOf(AgentExistsException.class);
        // The first registration is untouched.
        assertThat(registry.find("acme", "coding-agent").orElseThrow().displayName()).isEqualTo("Coding agent");
    }

    /** Review Focus 4: the key is (tenant, client): revoking in acme leaves globex's agent active. */
    @Test void sameClientIdInTwoTenantsIsIndependent() {
        registry.register("acme", "coding-agent", "Acme coder", ALICE_SUB, "acme-admin");
        registry.register("globex", "coding-agent", "Globex coder", "carol", "globex-admin");

        registry.setStatus("acme", "coding-agent", AgentStatus.REVOKED, "acme-admin");

        assertThat(registry.find("acme", "coding-agent").orElseThrow().status()).isEqualTo(AgentStatus.REVOKED);
        Agent globex = registry.find("globex", "coding-agent").orElseThrow();
        assertThat(globex.status()).isEqualTo(AgentStatus.ACTIVE);
        assertThat(globex.updatedBy()).isEqualTo("globex-admin");
    }

    @Test void setStatusIsIdempotentAndRecordsUpdatedBy() {
        Agent created = registry.register("acme", "coding-agent", "Coding agent", ALICE_SUB, "admin");

        Agent revoked = registry.setStatus("acme", "coding-agent", AgentStatus.REVOKED, "admin1").orElseThrow();
        assertThat(revoked.status()).isEqualTo(AgentStatus.REVOKED);
        assertThat(revoked.updatedBy()).isEqualTo("admin1");
        assertThat(revoked.updatedAt()).isAfterOrEqualTo(created.updatedAt());
        assertThat(revoked.createdAt()).isEqualTo(created.createdAt());

        // Revoking again changes nothing: same state, and the record still names who revoked it.
        Agent again = registry.setStatus("acme", "coding-agent", AgentStatus.REVOKED, "admin2").orElseThrow();
        assertThat(again).isEqualTo(revoked);

        Agent reinstated = registry.setStatus("acme", "coding-agent", AgentStatus.ACTIVE, "admin2").orElseThrow();
        assertThat(reinstated.status()).isEqualTo(AgentStatus.ACTIVE);
        assertThat(reinstated.updatedBy()).isEqualTo("admin2");
        assertThat(registry.find("acme", "coding-agent").orElseThrow()).isEqualTo(reinstated);
    }

    /**
     * Deterministic interleaving: a transaction revokes the row but has not committed; a second revoke
     * blocks on the row lock (we wait until Postgres reports the lock wait); then the first commits.
     * The second call must report the committed REVOKED state, not the status it saw before waiting.
     */
    @Test void concurrentSameStatusSetStatusReturnsTheCommittedState() throws Exception {
        registry.register("acme", "coding-agent", "Coding agent", ALICE_SUB, "admin");
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try (java.sql.Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try (var st = tx.prepareStatement(
                    "update agent set status = 'REVOKED', updated_at = now(), updated_by = 'first-admin'")) {
                st.executeUpdate();
            }
            var second = executor.submit(
                    () -> registry.setStatus("acme", "coding-agent", AgentStatus.REVOKED, "second-admin"));
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
            while (jdbc.sql("select count(*) from pg_stat_activity where wait_event_type = 'Lock' "
                    + "and query like 'update agent%'").query(Long.class).single() == 0) {
                assertThat(System.nanoTime()).as("second revoke should block on the row lock").isLessThan(deadline);
                Thread.sleep(20);
            }
            tx.commit();
            Agent result = second.get(20, java.util.concurrent.TimeUnit.SECONDS).orElseThrow();
            assertThat(result.status()).isEqualTo(AgentStatus.REVOKED);
            assertThat(result.updatedBy()).isEqualTo("first-admin"); // the second call changed nothing
        } finally {
            executor.shutdownNow();
        }
    }

    @Test void setStatusOnUnknownIsEmpty() {
        assertThat(registry.setStatus("acme", "ghost", AgentStatus.REVOKED, "admin")).isEmpty();
        assertThat(registry.find("acme", "ghost")).isEmpty(); // not created by the attempt
    }

    @Test void listIsTenantScopedAndOrdered() {
        registry.register("acme", "support-agent", "Support", BOB_SUB, "admin");
        registry.register("acme", "coding-agent", "Coding", ALICE_SUB, "admin");
        registry.register("globex", "billing-agent", "Billing", "carol", "admin");

        assertThat(registry.list("acme")).extracting(Agent::clientId).containsExactly("coding-agent", "support-agent");
        assertThat(registry.list("globex")).extracting(Agent::clientId).containsExactly("billing-agent");
        assertThat(registry.list("initech")).isEmpty();
    }

    /**
     * Ruling R2: a registry of its own over a DataSource on a closed local port, so the shared
     * container keeps running for the other tests. Every operation fails closed with
     * {@link RegistryUnavailableException}.
     */
    @Test void databaseDownThrowsRegistryUnavailable() throws Exception {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        var dataSource = new DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:" + closedPort + "/agents?connectTimeout=2", "nobody", "nothing");
        AgentRegistry down = new JdbcAgentRegistry(JdbcClient.create(dataSource));

        assertThatThrownBy(() -> down.find("acme", "coding-agent")).isInstanceOf(RegistryUnavailableException.class);
        assertThatThrownBy(() -> down.list("acme")).isInstanceOf(RegistryUnavailableException.class);
        assertThatThrownBy(() -> down.register("acme", "coding-agent", "C", ALICE_SUB, "admin"))
                .isInstanceOf(RegistryUnavailableException.class);
        assertThatThrownBy(() -> down.setStatus("acme", "coding-agent", AgentStatus.REVOKED, "admin"))
                .isInstanceOf(RegistryUnavailableException.class);
    }

    @Test void statusIsConstrainedInTheSchema() {
        registry.register("acme", "coding-agent", "Coding agent", ALICE_SUB, "admin");
        assertThatThrownBy(() -> jdbc.sql("update agent set status = 'MAYBE'").update())
                .hasMessageContaining("status");
        assertThat(List.of(AgentStatus.values())).containsExactly(AgentStatus.ACTIVE, AgentStatus.REVOKED);
    }
}
