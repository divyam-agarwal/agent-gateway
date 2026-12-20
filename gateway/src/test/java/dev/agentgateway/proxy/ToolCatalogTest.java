package dev.agentgateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.mockcrm.MockCrmApplication;
import dev.agentgateway.proxy.ToolCatalog.Route;
import dev.agentgateway.testsupport.StubDownstreamTransport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ToolCatalogTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final List<DownstreamClient> clients = new ArrayList<>();

    private DownstreamClient server(String id, StubDownstreamTransport t, boolean connect) throws Exception {
        var c = new DownstreamClient(id, t, TIMEOUT);
        if (connect) c.connect();
        clients.add(c);
        return c;
    }

    private DownstreamClient server(String id, String toolsJson) throws Exception {
        return server(id, StubDownstreamTransport.withTools(toolsJson), true);
    }

    private ToolCatalog catalog() {
        return new ToolCatalog(new DownstreamRegistry(clients));
    }

    private static List<String> names(ToolCatalog catalog) {
        return catalog.namespacedTools().stream().map(t -> t.get("name").asString()).toList();
    }

    @Test void namespacesByServerId() throws Exception {
        server("fs", "[{\"name\":\"read_text_file\"}]");
        server("crm", "[{\"name\":\"refund\"}]");
        assertThat(names(catalog())).containsExactlyInAnyOrder("fs.read_text_file", "crm.refund");
    }

    /** MCP tool names may contain dots; server ids may not, so the first dot always separates them. */
    @Test void resolvesOnFirstDotOnly() throws Exception {
        server("fs", "[{\"name\":\"files.read\"}]");
        ToolCatalog catalog = catalog();
        assertThat(names(catalog)).containsExactly("fs.files.read");
        assertThat(catalog.resolve("fs.files.read")).contains(new Route("fs", "files.read"));
        assertThat(catalog.resolve("fs.files")).isEmpty();
    }

    @Test void unknownServerOrToolIsEmpty() throws Exception {
        server("fs", "[{\"name\":\"read_text_file\"}]");
        ToolCatalog catalog = catalog();
        assertThat(catalog.resolve("nope.x")).isEmpty();
        assertThat(catalog.resolve("fs.nope")).isEmpty();
        assertThat(catalog.resolve("nodot")).isEmpty();
        assertThat(catalog.resolve("fs.")).isEmpty();
        assertThat(catalog.resolve(".read_text_file")).isEmpty();
        assertThat(catalog.resolve("fs.read_text_file")).contains(new Route("fs", "read_text_file"));
    }

    @Test void unavailableServerContributesNoTools() throws Exception {
        server("fs", "[{\"name\":\"read_text_file\"}]");
        server("crm", new StubDownstreamTransport((m, p) -> new ErrorResponse(null, -32001, "down", null)), false);
        ToolCatalog catalog = catalog();
        assertThat(names(catalog)).containsExactly("fs.read_text_file");
        assertThat(catalog.resolve("crm.refund")).isEmpty();
    }

    @Test void serverWhoseToolListFailsContributesNoTools() throws Exception {
        server("fs", "[{\"name\":\"read_text_file\"}]");
        server("crm", new StubDownstreamTransport((m, p) ->
                "tools/list".equals(m) ? new ErrorResponse(null, -32002, "timeout", null) : null), true);
        assertThat(names(catalog())).containsExactly("fs.read_text_file");
    }

    @Test void preservesSchemaAndDescription() throws Exception {
        String tool = "{\"name\":\"refund\",\"description\":\"Refund a deal\",\"inputSchema\":{\"type\":\"object\","
                + "\"properties\":{\"amount\":{\"type\":\"number\"}}},\"annotations\":{\"destructiveHint\":true}}";
        server("crm", "[" + tool + "]");
        JsonNode out = catalog().namespacedTools().getFirst();
        JsonNode expected = mapper.readTree(tool);
        ((tools.jackson.databind.node.ObjectNode) expected).put("name", "crm.refund");
        assertThat(out).isEqualTo(expected);
    }

    @Test void skipsToolsWithoutStringNameAndKeepsFirstDuplicate() throws Exception {
        server("fs", "[{\"description\":\"no name\"},{\"name\":5},{\"name\":\"\"},\"not-an-object\","
                + "{\"name\":\"a\",\"description\":\"first\"},{\"name\":\"a\",\"description\":\"second\"}]");
        List<JsonNode> tools = catalog().namespacedTools();
        assertThat(tools).hasSize(1);
        assertThat(tools.getFirst().get("name").asString()).isEqualTo("fs.a");
        assertThat(tools.getFirst().get("description").asString()).isEqualTo("first");
    }

    @Test void returnedToolsAreCopies() throws Exception {
        server("fs", "[{\"name\":\"a\"}]");
        ToolCatalog catalog = catalog();
        ((tools.jackson.databind.node.ObjectNode) catalog.namespacedTools().getFirst()).put("name", "evil.x");
        assertThat(names(catalog)).containsExactly("fs.a");
    }

    @Test void refreshOneServerReplacesOnlyItsTools() throws Exception {
        var fsTools = new AtomicReference<>("[{\"name\":\"a\"}]");
        server("fs", new StubDownstreamTransport((m, p) ->
                "tools/list".equals(m) ? StubDownstreamTransport.result("{\"tools\":" + fsTools.get() + "}") : null), true);
        server("crm", "[{\"name\":\"refund\"}]");
        ToolCatalog catalog = catalog();
        fsTools.set("[{\"name\":\"b\"}]");
        catalog.refresh("fs");
        assertThat(names(catalog)).containsExactlyInAnyOrder("fs.b", "crm.refund");
        assertThat(catalog.resolve("fs.a")).isEmpty();
        assertThat(catalog.resolve("fs.b")).contains(new Route("fs", "b"));
    }

    /**
     * Production wiring: the mock CRM is down when the gateway starts, then comes up. The registry's
     * background retry reconnects and the catalog lists its tools, with no call or manual refresh.
     */
    @Test void serverDownAtStartupAppearsOnceItComesUp() throws Exception {
        int port;
        try (var socket = new java.net.ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        new ApplicationContextRunner()
                .withBean(DownstreamRegistry.class)
                .withBean(ToolCatalog.class)
                .withPropertyValues("gateway.downstreams[0].id=crm", "gateway.downstreams[0].transport=HTTP",
                        "gateway.downstreams[0].url=http://127.0.0.1:" + port + "/mcp", "gateway.downstreams[0].timeout=2s")
                .run(ctx -> {
                    ToolCatalog catalog = ctx.getBean(ToolCatalog.class);
                    assertThat(catalog.namespacedTools()).isEmpty();
                    try (var crm = new SpringApplicationBuilder(MockCrmApplication.class)
                            .run("--server.port=" + port, "--logging.level.root=WARN")) {
                        await().atMost(Duration.ofSeconds(20)).until(() -> names(catalog).size() == 3);
                        assertThat(names(catalog)).allMatch(n -> n.startsWith("crm."));
                        assertThat(catalog.resolve(names(catalog).getFirst())).isPresent();
                    }
                });
    }

    /** After a restart the tool list is re-read: tools that changed across the restart are current. */
    @Test void toolsAreReloadedAfterReHandshake() throws Exception {
        var fsTools = new AtomicReference<>("[{\"name\":\"a\"}]");
        var t = new StubDownstreamTransport((m, p) ->
                "tools/list".equals(m) ? StubDownstreamTransport.result("{\"tools\":" + fsTools.get() + "}") : null);
        server("fs", t, true);
        ToolCatalog catalog = catalog();
        assertThat(names(catalog)).containsExactly("fs.a");
        fsTools.set("[{\"name\":\"b\"}]");
        t.fireConnectionLost();
        t.fireRestart();
        await().atMost(Duration.ofSeconds(5)).until(() -> names(catalog).equals(List.of("fs.b")));
    }
}
