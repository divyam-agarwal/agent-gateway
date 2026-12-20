package dev.agentgateway.testsupport;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One {@code postgres:18} container per test JVM, started on first use and shared by every
 * Postgres-backed test (Testcontainers' reaper removes it when the JVM exits). Tests that use it run
 * with the {@code pgtest} profile, which keeps DataSource and Flyway auto-configuration on, so the
 * real migration and the real {@code JdbcAgentRegistry} wiring are what they exercise.
 */
public final class TestPostgres {
    private static PostgreSQLContainer container;

    private TestPostgres() {}

    public static synchronized PostgreSQLContainer container() {
        if (container == null) {
            container = new PostgreSQLContainer("postgres:18");
            container.start();
        }
        return container;
    }

    /** Points {@code spring.datasource.*} at the shared container. */
    public static void register(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> container().getJdbcUrl());
        r.add("spring.datasource.username", () -> container().getUsername());
        r.add("spring.datasource.password", () -> container().getPassword());
    }
}
