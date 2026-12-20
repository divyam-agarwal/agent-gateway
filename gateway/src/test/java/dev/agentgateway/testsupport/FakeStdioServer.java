package dev.agentgateway.testsupport;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in MCP server for transport tests: newline-delimited JSON-RPC on stdin/stdout. Each request
 * is handled on its own thread so a {@code slow} call never blocks a later {@code die}. Launch with
 * {@link #command()}.
 *
 * <p>Methods: {@code echo} (result = params), {@code slow} (sleep {@code params.ms}, then echo),
 * {@code die} (exit 3), {@code big} (result = string of {@code params.bytes} chars, id first),
 * {@code big-id-last} (same, but the id comes after the result), {@code notify-me} (a
 * {@code notifications/message} then the result), {@code stderr} (100 KB to stderr, then echo),
 * {@code env} (result = this process's environment), {@code ask} (sends a server-initiated request
 * with id "s1" and answers with the result of the reply), {@code stop-reading} (never reads stdin
 * again and never replies).
 */
public final class FakeStdioServer {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final PrintStream OUT = new PrintStream(System.out, false, StandardCharsets.UTF_8);
    private static final Map<String, CompletableFuture<JsonNode>> AWAITING = new ConcurrentHashMap<>();

    public static List<String> command() {
        String java = ProcessHandle.current().info().command().orElse(System.getProperty("java.home") + "/bin/java");
        return List.of(java, "-cp", System.getProperty("java.class.path"), FakeStdioServer.class.getName());
    }

    public static void main(String[] args) throws Exception {
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            JsonNode msg = MAPPER.readTree(line);
            if (!msg.has("method")) {
                CompletableFuture<JsonNode> waiter = AWAITING.remove(msg.get("id").asString());
                if (waiter != null) waiter.complete(msg.get("result"));
                continue;
            }
            if (!msg.has("id")) continue; // notifications from the gateway are ignored
            if ("stop-reading".equals(msg.get("method").asString())) {
                Thread.sleep(Long.MAX_VALUE); // never read stdin again, so the gateway's writes back up
            }
            Thread.ofVirtual().start(() -> handle(msg));
        }
    }

    private static void handle(JsonNode req) {
        JsonNode id = req.get("id");
        JsonNode params = req.get("params");
        try {
            switch (req.get("method").asString()) {
                case "echo" -> reply(id, params);
                case "slow" -> {
                    Thread.sleep(params.get("ms").asLong());
                    reply(id, params);
                }
                case "die" -> Runtime.getRuntime().halt(3);
                case "big" -> write("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":\""
                        + "x".repeat(params.get("bytes").asInt()) + "\"}");
                case "big-id-last" -> write("{\"jsonrpc\":\"2.0\",\"result\":\""
                        + "x".repeat(params.get("bytes").asInt()) + "\",\"id\":" + id + "}");
                case "notify-me" -> {
                    write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\",\"params\":{\"level\":\"info\"}}");
                    reply(id, params);
                }
                case "stderr" -> {
                    System.err.print("e".repeat(50_000) + "\n" + "f".repeat(50_000));
                    System.err.flush();
                    reply(id, params);
                }
                case "env" -> {
                    ObjectNode env = MAPPER.createObjectNode();
                    new TreeMap<>(System.getenv()).forEach(env::put);
                    reply(id, env);
                }
                case "ask" -> {
                    var waiter = new CompletableFuture<JsonNode>();
                    AWAITING.put("s1", waiter);
                    write("{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"method\":\"sampling/createMessage\",\"params\":{}}");
                    reply(id, waiter.get());
                }
                default -> write("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void reply(JsonNode id, JsonNode result) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("jsonrpc", "2.0");
        o.set("id", id);
        o.set("result", result == null ? MAPPER.nullNode() : result);
        write(MAPPER.writeValueAsString(o));
    }

    private static void write(String line) {
        synchronized (OUT) {
            OUT.print(line + "\n");
            OUT.flush();
        }
    }

    private FakeStdioServer() {}
}
