package dev.agentgateway.e2e;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import dev.agentgateway.registry.AgentRegistry;
import dev.agentgateway.testsupport.InMemoryAgentRegistry;
import dev.agentgateway.testsupport.MockCrm;
import dev.agentgateway.testsupport.TestIdentity;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.ClientCapabilities;
import io.modelcontextprotocol.spec.McpSchema.Implementation;
import io.modelcontextprotocol.spec.McpSchema.InitializeRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCMessage;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCNotification;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCRequest;
import io.modelcontextprotocol.spec.McpSchema.JSONRPCResponse;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import io.modelcontextprotocol.spec.ProtocolVersions;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import reactor.core.publisher.Mono;
import tools.jackson.databind.json.JsonMapper;

/**
 * The whole M1 stack with real parts on both sides: the official filesystem MCP server
 * ({@value #FS_PACKAGE}, stdio, spawned by the gateway) and the mock CRM (Streamable HTTP) behind the
 * gateway, and the official MCP Java SDK client in front of it — a client we did not write, so this
 * proves wire interoperability rather than agreement with our own codec.
 *
 * <p>Needs Node and npm (the filesystem server is installed into {@code build/e2e-node} at a pinned
 * version); skipped where they are absent so {@code ./gradlew build} still passes without Node.
 */
@SpringBootTest(webEnvironment = RANDOM_PORT)
@ActiveProfiles("test")
@DirtiesContext
@Timeout(120)
class EndToEndTest {
    /** No database in this test: the agent its tokens name is registered and ACTIVE. */
    @TestBean AgentRegistry agents;

    static AgentRegistry agents() {
        return new InMemoryAgentRegistry().active("test", "test-agent");
    }

    static final String FS_PACKAGE = "@modelcontextprotocol/server-filesystem@2.5.0";
    private static final Path NODE_DIR = Path.of("build", "e2e-node").toAbsolutePath();
    private static final Path FS_BIN = NODE_DIR.resolve("node_modules/.bin/mcp-server-filesystem");
    private static final Path FS_PACKAGE_JSON =
            NODE_DIR.resolve("node_modules/@modelcontextprotocol/server-filesystem/package.json");

    private static Path workspace;
    private static ConfigurableApplicationContext crm;

    @LocalServerPort int port;
    private McpSyncClient client;

    @BeforeAll static void startDownstreams() throws Exception {
        assumeTrue(succeeds("node", "--version") && succeeds("npm", "--version"),
                "Node and npm are required for the end-to-end test");
        if (!Files.isExecutable(FS_BIN) || !installedVersionIs("2.5.0")) {
            Files.createDirectories(NODE_DIR);
            assertThat(run(Duration.ofMinutes(3), "npm", "install", "--prefix", NODE_DIR.toString(),
                    "--no-audit", "--no-fund", "--loglevel=error", FS_PACKAGE))
                    .as("npm install " + FS_PACKAGE).isZero();
        }
        // toRealPath: the fs server compares requested paths against its resolved allowed directory.
        workspace = Path.of("..", "demo", "workspace").toAbsolutePath().normalize().toRealPath();
        crm = MockCrm.start("--server.port=0");
    }

    @AfterAll static void stopDownstreams() {
        if (crm != null) crm.close();
    }

    @DynamicPropertySource static void downstreams(DynamicPropertyRegistry registry) {
        TestIdentity.register(registry, "test");
        registry.add("gateway.downstreams[0].id", () -> "fs");
        registry.add("gateway.downstreams[0].transport", () -> "STDIO");
        registry.add("gateway.downstreams[0].command[0]", FS_BIN::toString);
        registry.add("gateway.downstreams[0].command[1]", () -> workspace.toString());
        registry.add("gateway.downstreams[1].id", () -> "crm");
        registry.add("gateway.downstreams[1].transport", () -> "HTTP");
        registry.add("gateway.downstreams[1].url",
                () -> "http://127.0.0.1:" + crm.getEnvironment().getProperty("local.server.port") + "/mcp");
    }

    /**
     * The SDK's Streamable HTTP transport to the gateway, sending a fresh test token on every request
     * (POST, GET and DELETE) through the SDK's own request customizer, as a real agent would.
     */
    private HttpClientStreamableHttpTransport gatewayTransport() {
        return HttpClientStreamableHttpTransport.builder("http://127.0.0.1:" + port)
                .endpoint("/mcp")
                .jsonMapper(new JacksonMcpJsonMapper(JsonMapper.builder().build()))
                .httpRequestCustomizer((request, method, uri, body, context) ->
                        request.header("Authorization", "Bearer " + TestIdentity.token("test", "alice", "test-agent")))
                .build();
    }

    @BeforeEach void connect() {
        var transport = gatewayTransport();
        client = McpClient.sync(transport)
                .clientInfo(Implementation.builder("e2e-sdk-client", "0").build())
                .requestTimeout(Duration.ofSeconds(30))
                .build();
        client.initialize();
    }

    @AfterEach void disconnect() {
        if (client != null) client.closeGracefully();
    }

    @Test void listsToolsFromBothServersNamespaced() {
        assertThat(toolNames())
                .contains("crm.refund", "crm.get_deal", "fs.read_text_file")
                .allMatch(n -> n.startsWith("fs.") || n.startsWith("crm."));
    }

    @Test void readsFileThroughFsServer() {
        CallToolResult result = call("fs.read_text_file",
                Map.of("path", workspace.resolve("src/hello.txt").toString()));
        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(text(result)).contains("hello");
    }

    @Test void callsCrmThroughGateway() {
        CallToolResult result = call("crm.get_deal", Map.of("dealId", "D-100"));
        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(text(result)).contains("Acme");
    }

    /**
     * The gateway advertises only {@code tools}, so the SDK client refuses {@code listResources()}
     * itself, before anything is sent.
     */
    @Test void sdkClientSeesNoResourcesCapability() {
        assertThat(client.getServerCapabilities().resources()).isNull();
        assertThat(catchThrowable(() -> client.listResources()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("resources capability");
    }

    /**
     * Default-deny end to end: an SDK transport that does send {@code resources/list} (bypassing the
     * client's capability check, as a misbehaving agent would) gets {@code -32601} from the gateway.
     */
    @Test void resourcesListIsDeniedOnTheWire() throws Exception {
        BlockingQueue<JSONRPCMessage> received = new LinkedBlockingQueue<>();
        var transport = gatewayTransport();
        transport.connect(incoming -> incoming.doOnNext(received::add).then(Mono.empty())).block();
        try {
            var init = InitializeRequest.builder(ProtocolVersions.MCP_2025_11_25,
                    ClientCapabilities.builder().build(), Implementation.builder("e2e-raw", "0").build()).build();
            transport.sendMessage(new JSONRPCRequest("2.0", McpSchema.METHOD_INITIALIZE, "init-1", init)).block();
            assertThat(responseTo("init-1", received).error()).isNull();
            transport.sendMessage(new JSONRPCNotification("2.0", McpSchema.METHOD_NOTIFICATION_INITIALIZED, null)).block();

            transport.sendMessage(new JSONRPCRequest("2.0", McpSchema.METHOD_RESOURCES_LIST, "res-1", Map.of())).block();
            JSONRPCResponse denied = responseTo("res-1", received);
            assertThat(denied.result()).isNull();
            assertThat(denied.error().code()).isEqualTo(-32601);
        } finally {
            transport.closeGracefully().block();
        }
    }

    private static JSONRPCResponse responseTo(Object id, BlockingQueue<JSONRPCMessage> received)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            JSONRPCMessage m = received.poll(1, TimeUnit.SECONDS);
            if (m instanceof JSONRPCResponse r && id.equals(r.id())) return r;
        }
        throw new AssertionError("no response to " + id);
    }

    private List<String> toolNames() {
        return client.listTools().tools().stream().map(Tool::name).toList();
    }

    private CallToolResult call(String tool, Map<String, Object> args) {
        return client.callTool(CallToolRequest.builder(tool).arguments(args).build());
    }

    private static String text(CallToolResult result) {
        return result.content().stream()
                .filter(TextContent.class::isInstance)
                .map(c -> ((TextContent) c).text())
                .collect(Collectors.joining("\n"));
    }

    private static boolean installedVersionIs(String version) throws IOException {
        return Files.exists(FS_PACKAGE_JSON)
                && JsonMapper.builder().build().readTree(FS_PACKAGE_JSON.toFile()).path("version").asString().equals(version);
    }

    private static boolean succeeds(String... command) {
        try {
            return run(Duration.ofSeconds(30), command) == 0;
        } catch (IOException e) {
            return false; // not installed
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static int run(Duration timeout, String... command) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
            p.destroyForcibly();
            return -1;
        }
        return p.exitValue();
    }
}
