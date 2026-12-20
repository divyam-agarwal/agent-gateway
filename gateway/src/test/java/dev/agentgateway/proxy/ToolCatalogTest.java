package dev.agentgateway.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.proxy.ToolCatalog.Route;
import dev.agentgateway.testsupport.StubDownstreamTransport;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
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

    /** A server down at startup that recovers through the on-demand handshake appears without a manual refresh. */
    @Test void serverRecoveringAfterStartupAppearsAfterHandshake() throws Exception {
        var up = new java.util.concurrent.atomic.AtomicBoolean();
        var t = new StubDownstreamTransport((m, p) -> {
            if ("initialize".equals(m) && !up.get()) return new ErrorResponse(null, -32001, "down", null);
            return "tools/list".equals(m) ? StubDownstreamTransport.result("{\"tools\":[{\"name\":\"refund\"}]}") : null;
        });
        DownstreamClient crm = new DownstreamClient("crm", t, TIMEOUT);
        clients.add(crm);
        assertThatThrownBy(crm::connect).isInstanceOf(java.io.IOException.class);
        ToolCatalog catalog = catalog();
        assertThat(names(catalog)).isEmpty();

        up.set(true);
        crm.callTool("refund", null); // fails fast, but starts a handshake
        await().atMost(Duration.ofSeconds(5)).until(() -> names(catalog).contains("crm.refund"));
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
