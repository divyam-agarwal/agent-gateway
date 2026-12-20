package dev.agentgateway.testsupport;

import dev.agentgateway.mockcrm.MockCrmApplication;
import java.util.stream.Stream;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

/**
 * Starts the mock CRM in the test JVM. It shares the gateway's test classpath, where JDBC and Flyway
 * now are, so their auto-configuration is switched off for it: the mock CRM has no database.
 */
public final class MockCrm {
    private static final String NO_DATABASE = "--spring.autoconfigure.exclude="
            + "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
            + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration";

    private MockCrm() {}

    public static ConfigurableApplicationContext start(String... args) {
        return new SpringApplicationBuilder(MockCrmApplication.class)
                .run(Stream.concat(Stream.of(args), Stream.of(NO_DATABASE)).toArray(String[]::new));
    }
}
