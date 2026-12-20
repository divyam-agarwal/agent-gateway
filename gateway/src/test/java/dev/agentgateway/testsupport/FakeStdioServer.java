package dev.agentgateway.testsupport;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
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
 *
 * <p>MCP methods: {@code initialize} (answers protocol {@code 2025-11-25}; delayed by env
 * {@code FAKE_INIT_DELAY_MS} if set), {@code tools/list} (two pages linked by {@code nextCursor}:
 * {@code read_text_file} and {@code files.read}, then {@code write_file}), {@code tools/call}
 * (refused with {@code -32600} unless {@code initialize} and {@code notifications/initialized} were
 * seen; tool {@code die} exits; any other tool first sleeps {@code arguments.sleepMs} if given, then
 * answers with its name, arguments, this process's pid and how many {@code initialize} requests it
 * has seen). Tools that make the server talk first: {@code emit-list-changed} (adds tool
 * {@code arguments.add}, default {@code new_tool}, to the list, then sends two
 * {@code notifications/tools/list_changed} 50 ms apart), {@code progress} (one progress notification
 * with a token it was never given, then {@code arguments.count} (default 3) carrying
 * {@code _meta.progressToken}, then a result whose {@code structuredContent.receivedToken} is the token
 * it received), {@code ask-sampling} (sends a server-initiated request, method
 * {@code arguments.method}, default {@code sampling/createMessage}, and answers with the reply it got
 * in {@code structuredContent.reply}), {@code log} (a {@code notifications/message}, then a result).
 *
 * <p>Environment: {@code FAKE_TOOLS} (comma-separated names) replaces the two-page tool list with one
 * page of those tools; {@code FAKE_RECORD} names a file to which every line received on stdin is
 * appended verbatim, before it is handled, so tests can assert exactly what reached the server.
 */
public final class FakeStdioServer {
    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final PrintStream OUT = new PrintStream(System.out, false, StandardCharsets.UTF_8);
    private static final Map<String, CompletableFuture<JsonNode>> AWAITING = new ConcurrentHashMap<>();
    private static final AtomicInteger INITIALIZE_COUNT = new AtomicInteger();
    private static final AtomicInteger SERVER_REQUEST_IDS = new AtomicInteger();
    /** Tools added by {@code emit-list-changed}; listed after the {@code FAKE_TOOLS} ones. */
    private static final Set<String> ADDED_TOOLS = ConcurrentHashMap.newKeySet();
    private static volatile boolean initializedNotified;

    public static List<String> command() {
        String java = ProcessHandle.current().info().command().orElse(System.getProperty("java.home") + "/bin/java");
        return List.of(java, "-cp", System.getProperty("java.class.path"), FakeStdioServer.class.getName());
    }

    public static void main(String[] args) throws Exception {
        var in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        String record = System.getenv("FAKE_RECORD");
        while ((line = in.readLine()) != null) {
            if (record != null) {
                Files.writeString(Path.of(record), line + "\n", StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
            JsonNode msg = MAPPER.readTree(line);
            if (!msg.has("method")) {
                CompletableFuture<JsonNode> waiter = AWAITING.remove(msg.get("id").asString());
                if (waiter != null) waiter.complete(msg);
                continue;
            }
            if (!msg.has("id")) { // other notifications from the gateway are ignored
                if ("notifications/initialized".equals(msg.get("method").asString())) initializedNotified = true;
                continue;
            }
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
                    reply(id, waiter.get().get("result"));
                }
                case "initialize" -> {
                    String delay = System.getenv("FAKE_INIT_DELAY_MS");
                    if (delay != null) Thread.sleep(Long.parseLong(delay));
                    INITIALIZE_COUNT.incrementAndGet();
                    reply(id, MAPPER.readTree("{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{\"tools\":{}},"
                            + "\"serverInfo\":{\"name\":\"fake\",\"version\":\"1\"}}"));
                }
                case "tools/list" -> {
                    String only = System.getenv("FAKE_TOOLS");
                    if (only != null) {
                        ObjectNode page = MAPPER.createObjectNode();
                        var tools = page.putArray("tools");
                        for (String name : only.split(",")) {
                            tools.addObject().put("name", name).putObject("inputSchema").put("type", "object");
                        }
                        for (String name : ADDED_TOOLS) {
                            tools.addObject().put("name", name).putObject("inputSchema").put("type", "object");
                        }
                        reply(id, page);
                        return;
                    }
                    boolean secondPage = params != null && "page-2".equals(params.path("cursor").asString(null));
                    reply(id, MAPPER.readTree(secondPage
                            ? "{\"tools\":[{\"name\":\"write_file\",\"inputSchema\":{\"type\":\"object\"}}]}"
                            : "{\"tools\":[{\"name\":\"read_text_file\",\"inputSchema\":{\"type\":\"object\"}},"
                                    + "{\"name\":\"files.read\",\"inputSchema\":{\"type\":\"object\"}}],"
                                    + "\"nextCursor\":\"page-2\"}"));
                }
                case "tools/call" -> {
                    if (INITIALIZE_COUNT.get() == 0 || !initializedNotified) {
                        write("{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"error\":{\"code\":-32600,\"message\":\"not initialized\"}}");
                        return;
                    }
                    String tool = params.get("name").asString();
                    if ("die".equals(tool)) Runtime.getRuntime().halt(3);
                    if (downstreamTrafficTool(id, tool, params)) return;
                    JsonNode sleep = params.path("arguments").path("sleepMs");
                    if (sleep.isNumber()) Thread.sleep(sleep.asLong());
                    ObjectNode result = MAPPER.createObjectNode();
                    result.putArray("content").addObject().put("type", "text").put("text", "called " + tool);
                    ObjectNode structured = result.putObject("structuredContent");
                    structured.put("tool", tool);
                    structured.set("arguments", params.get("arguments"));
                    structured.put("pid", ProcessHandle.current().pid());
                    structured.put("initializeCount", INITIALIZE_COUNT.get());
                    reply(id, result);
                }
                default -> write("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32601,\"message\":\"Method not found\"}}");
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The tools/call tools that make the server talk first; true if {@code tool} was one of them. */
    private static boolean downstreamTrafficTool(JsonNode id, String tool, JsonNode params) throws Exception {
        JsonNode arguments = params.path("arguments");
        switch (tool) {
            case "emit-list-changed" -> {
                ADDED_TOOLS.add(arguments.path("add").asString("new_tool"));
                write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
                Thread.sleep(50);
                write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/tools/list_changed\"}");
                reply(id, textResult("changed"));
            }
            case "progress" -> {
                JsonNode token = params.path("_meta").path("progressToken");
                int count = arguments.path("count").asInt(3);
                write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\","
                        + "\"params\":{\"progressToken\":\"not-a-token-we-were-given\",\"progress\":99}}");
                for (int i = 1; i <= count; i++) {
                    ObjectNode n = MAPPER.createObjectNode();
                    n.put("jsonrpc", "2.0");
                    n.put("method", "notifications/progress");
                    ObjectNode p = n.putObject("params");
                    p.set("progressToken", token);
                    p.put("progress", i);
                    p.put("total", count);
                    p.put("message", "step " + i);
                    p.put("extra", "not relayed");
                    write(MAPPER.writeValueAsString(n));
                    if (count > 3) Thread.sleep(0, 200_000); // pace long runs so a reader can keep up
                }
                ObjectNode result = textResult("done");
                result.putObject("structuredContent").set("receivedToken", token);
                reply(id, result);
            }
            case "ask-sampling" -> {
                String serverId = "s-" + SERVER_REQUEST_IDS.incrementAndGet();
                var waiter = new CompletableFuture<JsonNode>();
                AWAITING.put(serverId, waiter);
                write("{\"jsonrpc\":\"2.0\",\"id\":\"" + serverId + "\",\"method\":\""
                        + arguments.path("method").asString("sampling/createMessage") + "\",\"params\":{}}");
                ObjectNode result = textResult("asked");
                result.putObject("structuredContent").set("reply", waiter.get());
                reply(id, result);
            }
            case "log" -> {
                write("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/message\","
                        + "\"params\":{\"level\":\"info\",\"data\":\"secret log line\"}}");
                reply(id, textResult("logged"));
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private static ObjectNode textResult(String text) {
        ObjectNode result = MAPPER.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return result;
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
