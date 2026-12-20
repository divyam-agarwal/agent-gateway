package dev.agentgateway.downstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.awaitility.Awaitility.await;

import dev.agentgateway.downstream.DownstreamProperties.Transport;
import dev.agentgateway.testsupport.FakeStdioServer;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

@Timeout(60)
class DownstreamRegistryTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner().withBean(DownstreamRegistry.class);

    private static void assertStartupFails(ApplicationContextRunner r, String messageFragment) {
        r.run(ctx -> {
            assertThat(ctx).hasFailed();
            assertThat(ctx.getStartupFailure()).rootCause().hasMessageContaining(messageFragment);
        });
    }

    private static String[] stdioFake(String prefix) {
        List<String> props = new ArrayList<>();
        List<String> command = FakeStdioServer.command();
        for (int i = 0; i < command.size(); i++) props.add(prefix + ".command[" + i + "]=" + command.get(i));
        props.add(prefix + ".transport=STDIO");
        return props.toArray(String[]::new);
    }

    @Test void rejectsServerIdWithDot() {
        assertStartupFails(runner.withPropertyValues(stdioFake("gateway.downstreams[0]"))
                .withPropertyValues("gateway.downstreams[0].id=f.s"), "f.s");
    }

    @Test void rejectsServerIdsOutsideThePattern() {
        for (String bad : new String[] {"Fs", "1fs", "-fs", "a".repeat(33), "fs_1", ""}) {
            assertStartupFails(runner.withPropertyValues(stdioFake("gateway.downstreams[0]"))
                    .withPropertyValues("gateway.downstreams[0].id=" + bad), "id");
        }
    }

    @Test void rejectsDuplicateServerIds() {
        assertStartupFails(runner
                .withPropertyValues(stdioFake("gateway.downstreams[0]"))
                .withPropertyValues("gateway.downstreams[0].id=fs")
                .withPropertyValues("gateway.downstreams[1].id=fs", "gateway.downstreams[1].transport=HTTP",
                        "gateway.downstreams[1].url=http://127.0.0.1:1/mcp"), "duplicate");
    }

    @Test void rejectsIncompleteEntries() {
        assertStartupFails(runner.withPropertyValues("gateway.downstreams[0].id=fs", "gateway.downstreams[0].transport=STDIO"), "command");
        assertStartupFails(runner.withPropertyValues("gateway.downstreams[0].id=crm", "gateway.downstreams[0].transport=HTTP"), "url");
        assertStartupFails(runner.withPropertyValues("gateway.downstreams[0].id=crm"), "transport");
    }

    @Test void noDownstreamsConfiguredIsEmpty() {
        runner.run(ctx -> assertThat(ctx.getBean(DownstreamRegistry.class).all()).isEmpty());
    }

    @Test void connectsConfiguredServersAndAppliesDefaultTimeout() {
        runner.withPropertyValues(stdioFake("gateway.downstreams[0]"))
                .withPropertyValues("gateway.downstreams[0].id=fs")
                .run(ctx -> {
                    DownstreamRegistry registry = ctx.getBean(DownstreamRegistry.class);
                    assertThat(registry.all()).extracting(DownstreamClient::serverId).containsExactly("fs");
                    DownstreamClient fs = registry.get("fs").orElseThrow();
                    assertThat(fs.isAvailable()).isTrue();
                    assertThat(fs.timeout()).isEqualTo(Duration.ofSeconds(30));
                    assertThat(fs.listTools()).hasSize(3);
                    assertThat(registry.get("nope")).isEmpty();
                });
    }

    /** A downstream that cannot be reached at startup is unavailable, but the gateway still starts. */
    @Test void serversFailingToConnectAreUnavailableAndStartupContinues() {
        runner.withPropertyValues(
                        "gateway.downstreams[0].id=fs", "gateway.downstreams[0].transport=STDIO",
                        "gateway.downstreams[0].command[0]=/nonexistent/mcp-server",
                        "gateway.downstreams[1].id=crm", "gateway.downstreams[1].transport=HTTP",
                        "gateway.downstreams[1].url=http://127.0.0.1:1/mcp", "gateway.downstreams[1].timeout=2s")
                .run(ctx -> {
                    assertThat(ctx).hasNotFailed();
                    DownstreamRegistry registry = ctx.getBean(DownstreamRegistry.class);
                    assertThat(registry.all()).hasSize(2);
                    assertThat(registry.all()).noneMatch(DownstreamClient::isAvailable);
                    assertThat(registry.get("crm").orElseThrow().timeout()).isEqualTo(Duration.ofSeconds(2));
                });
    }

    /** The shipped example must bind; checked without connecting, so no npx or mock CRM is needed. */
    @Test void closingTheRegistryStopsBackgroundRetries() {
        var registry = new java.util.concurrent.atomic.AtomicReference<DownstreamRegistry>();
        runner.withPropertyValues("gateway.downstreams[0].id=crm", "gateway.downstreams[0].transport=HTTP",
                        "gateway.downstreams[0].url=http://127.0.0.1:1/mcp", "gateway.downstreams[0].timeout=2s")
                .run(ctx -> {
                    registry.set(ctx.getBean(DownstreamRegistry.class));
                    assertThat(registry.get().retrying()).isTrue();
                });
        await().atMost(Duration.ofSeconds(5)).until(() -> !registry.get().retrying());
    }

    @Test void shippedApplicationYamlBinds() throws Exception {
        var env = new StandardEnvironment();
        new YamlPropertySourceLoader().load("app", new ClassPathResource("application.yml"))
                .forEach(env.getPropertySources()::addLast);
        List<DownstreamProperties> config = Binder.get(env)
                .bind("gateway.downstreams", Bindable.listOf(DownstreamProperties.class)).get();
        assertThat(config).extracting(DownstreamProperties::id, DownstreamProperties::transport)
                .containsExactly(tuple("fs", Transport.STDIO), tuple("crm", Transport.HTTP));
        assertThat(config.getFirst().command())
                .containsExactly("npx", "-y", "@modelcontextprotocol/server-filesystem@2.5.0", "/workspace");
        assertThat(config.get(1).url()).isEqualTo(URI.create("http://localhost:8081/mcp"));
        assertThat(config).allMatch(p -> p.timeout().equals(Duration.ofSeconds(30)));
    }
}
