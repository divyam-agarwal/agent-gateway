package dev.agentgateway.proxy;

import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_UNAVAILABLE;
import static dev.agentgateway.jsonrpc.GatewayErrors.INVALID_PARAMS;
import static dev.agentgateway.jsonrpc.GatewayErrors.INVALID_REQUEST;
import static dev.agentgateway.jsonrpc.GatewayErrors.METHOD_NOT_PERMITTED;
import static dev.agentgateway.jsonrpc.GatewayErrors.PARSE_ERROR;
import static dev.agentgateway.jsonrpc.GatewayErrors.TOO_MANY_SESSIONS;
import static dev.agentgateway.jsonrpc.GatewayErrors.error;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
import dev.agentgateway.identity.CallerAuthentication;
import dev.agentgateway.identity.CallerIdentity;
import dev.agentgateway.jsonrpc.JsonRpcCodec;
import dev.agentgateway.jsonrpc.JsonRpcException;
import dev.agentgateway.jsonrpc.JsonRpcMessage;
import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import dev.agentgateway.proxy.MethodVerdicts.Verdict;
import dev.agentgateway.proxy.ToolCatalog.Route;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The gateway's MCP Streamable HTTP endpoint for agents (design §5.3). Every message gets an explicit
 * verdict from {@link MethodVerdicts}; anything not listed there is answered by the gateway itself
 * and never reaches a downstream.
 *
 * <p>The body is read as raw bytes, bounded at {@value #MAX_BODY_BYTES} bytes, and parsed only by
 * {@link JsonRpcCodec}, so what is authorized and forwarded is exactly what the strict codec read,
 * not what some other binder made of it. Agent-chosen ids never reach a downstream (the transport
 * assigns wire ids); every reply carries the agent's own id node back, whatever the downstream sent.
 * Ambiguous framing (duplicate session or protocol headers) is rejected rather than interpreted.
 *
 * <p>Downstream→agent traffic (ADR-0003): a {@code tools/call} carrying a string or integer
 * {@code _meta.progressToken}, from an agent that accepts {@code text/event-stream}, is answered with
 * an event stream: the call's progress (at most {@value #MAX_RELAYED_PROGRESS} events, under the
 * agent's own token), then the response, then the stream closes. {@code GET /mcp} opens (or replaces)
 * the session's one notification stream ({@link AgentEventStreams}).
 *
 * <p>Sessions are bound to their principal (ADR-0006): every lookup of an agent-supplied session id
 * goes through {@link SessionManager#findOwned} with the authenticated caller, so a session owned by
 * anyone else is answered by the very same 404 as an unknown id, and no request can use, stream
 * from or end another principal's session.
 */
@RestController
public class McpEndpointController {
    private static final Logger log = LoggerFactory.getLogger(McpEndpointController.class);

    static final String PROTOCOL_VERSION = "2025-11-25";
    static final String SERVER_NAME = "agent-gateway";
    static final String SERVER_VERSION = "0.1.0";
    static final int MAX_BODY_BYTES = 1_048_576;
    static final int MAX_RELAYED_PROGRESS = 1000;
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final JsonRpcCodec codec = new JsonRpcCodec();
    private final SessionManager sessions;
    private final ToolCatalog catalog;
    private final DownstreamRegistry registry;
    private final AgentEventStreams streams;

    public McpEndpointController(SessionManager sessions, ToolCatalog catalog, DownstreamRegistry registry,
            AgentEventStreams streams) {
        this.sessions = sessions;
        this.catalog = catalog;
        this.registry = registry;
        this.streams = streams;
    }

    /** An early refusal: the HTTP status and the JSON-RPC error that explains it. */
    private static final class Rejection extends Exception {
        final HttpStatus status;
        final ErrorResponse error;

        Rejection(HttpStatus status, JsonNode id, int code, String message) {
            super(message, null, false, false);
            this.status = status;
            this.error = error(id, code, message);
        }
    }

    @PostMapping("/mcp")
    public ResponseEntity<byte[]> post(HttpServletRequest request, HttpServletResponse response) {
        try {
            requireJsonContentType(request);
            requireAcceptable(request);
            JsonRpcMessage message = parse(readBody(request));
            JsonNode id = message instanceof Request r ? r.id() : null;
            requireSupportedProtocolHeader(request, id);
            Optional<String> sessionId = singleHeader(request, SESSION_HEADER, id);
            Verdict verdict = MethodVerdicts.forAgentMessage(message);
            log.debug("agent {} {}: verdict {}", kind(message), safe(methodOf(message)), verdict);
            CallerIdentity caller = caller();

            if (message instanceof Request r && "initialize".equals(r.method())) {
                return initialize(r, sessionId, caller);
            }
            requireLiveSession(sessionId, id, caller);
            if (verdict == Verdict.CALL_TOOL && message instanceof Request r
                    && acceptsEventStream(request) && hasProgressToken(r)) {
                return streamToolCall(r, response);
            }
            return dispatch(message, verdict);
        } catch (Rejection e) {
            return reply(e.status, e.error, null);
        }
    }

    /**
     * The session's notification stream. Requires {@code Accept: text/event-stream} (else 405) and a
     * live session (400/404 as for POST). A session has one stream: a new GET replaces the old one, so
     * an agent can reconnect even before the gateway has noticed its old connection die. Refusals are
     * written directly, as JSON, because a successful answer is an emitter, not a body.
     */
    @GetMapping("/mcp")
    public ResponseEntity<SseEmitter> get(HttpServletRequest request, HttpServletResponse response) throws IOException {
        try {
            if (!acceptsEventStream(request)) {
                throw new Rejection(HttpStatus.METHOD_NOT_ALLOWED, null, INVALID_REQUEST,
                        "GET /mcp requires Accept: text/event-stream");
            }
            requireSupportedProtocolHeader(request, null);
            CallerIdentity caller = caller();
            McpSession session = requireLiveSession(singleHeader(request, SESSION_HEADER, null), null, caller);
            SseEmitter emitter = new SseEmitter(0L); // no timeout: it lives as long as the session
            streams.register(session.id(), emitter); // replaces (and completes) any earlier stream
            // Ended between the lookup and the registration: its end listener has already run.
            // (Owner checked again for uniformity; a session's owner never changes.)
            if (sessions.findOwned(session.id(), caller).isEmpty()) streams.complete(session.id());
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-cache").body(emitter);
        } catch (Rejection e) {
            if (e.status == HttpStatus.METHOD_NOT_ALLOWED) response.setHeader(HttpHeaders.ALLOW, "GET, POST, DELETE");
            writeDirectly(response, reply(e.status, e.error, null));
            return null;
        }
    }

    @DeleteMapping("/mcp")
    public ResponseEntity<byte[]> delete(HttpServletRequest request) {
        try {
            requireSupportedProtocolHeader(request, null);
            Optional<String> sessionId = singleHeader(request, SESSION_HEADER, null);
            McpSession session = requireLiveSession(sessionId, null, caller());
            sessions.terminate(session.id());
            return ResponseEntity.noContent().build();
        } catch (Rejection e) {
            return reply(e.status, e.error, null);
        }
    }

    // ---- per-verdict handling --------------------------------------------------------------------

    private ResponseEntity<byte[]> initialize(Request r, Optional<String> sessionId, CallerIdentity caller)
            throws Rejection {
        if (sessionId.isPresent()) {
            requireLiveSession(sessionId, r.id(), caller); // unknown or foreign id ⇒ 404 like any other request
            throw new Rejection(HttpStatus.BAD_REQUEST, r.id(), INVALID_REQUEST, "Session is already initialized");
        }
        McpSession session;
        try {
            // Whatever version the agent asked for, we answer with the one we support (MCP lifecycle).
            session = sessions.create(PROTOCOL_VERSION, caller);
        } catch (SessionManager.PrincipalSessionLimitException e) {
            log.warn("refused initialize: per-principal session limit reached for {}", safe(caller.toString()));
            throw new Rejection(HttpStatus.TOO_MANY_REQUESTS, r.id(), TOO_MANY_SESSIONS, "Too many sessions");
        } catch (SessionManager.TooManySessionsException e) {
            log.warn("refused initialize: live session limit reached");
            throw new Rejection(HttpStatus.SERVICE_UNAVAILABLE, r.id(), DOWNSTREAM_UNAVAILABLE, "Too many sessions");
        }
        ObjectNode result = JSON.objectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        result.putObject("capabilities").putObject("tools").put("listChanged", true);
        result.putObject("serverInfo").put("name", SERVER_NAME).put("version", SERVER_VERSION);
        return reply(HttpStatus.OK, new Response(r.id(), result), session.id());
    }

    private ResponseEntity<byte[]> dispatch(JsonRpcMessage message, Verdict verdict) {
        if (!(message instanceof Request r)) {
            return switch (message) {
                case Notification n when verdict == Verdict.ACCEPT_NOTIFICATION -> ResponseEntity.accepted().build();
                // No id to answer, so the refusal goes in the HTTP status.
                case Notification n -> reply(HttpStatus.BAD_REQUEST,
                        error(null, METHOD_NOT_PERMITTED, "Method not permitted by gateway"), null);
                default -> reply(HttpStatus.BAD_REQUEST,
                        error(null, INVALID_REQUEST, "Unexpected response: the gateway sent no request"), null);
            };
        }
        JsonRpcMessage answer = switch (verdict) {
            case GATEWAY_HANDLED -> "ping".equals(r.method())
                    ? new Response(r.id(), JSON.objectNode())
                    : denied(r);
            case LIST_TOOLS -> listTools(r);
            case CALL_TOOL -> callTool(r);
            case ACCEPT_NOTIFICATION, DENY -> denied(r);
        };
        return reply(HttpStatus.OK, answer, null);
    }

    private static ErrorResponse denied(Request r) {
        return error(r.id(), METHOD_NOT_PERMITTED, "Method not permitted by gateway");
    }

    /** One page with every tool; {@code cursor} is ignored because there is no second page. */
    private Response listTools(Request r) {
        ObjectNode result = JSON.objectNode();
        result.putArray("tools").addAll(catalog.namespacedTools());
        return new Response(r.id(), result);
    }

    /** A resolved {@code tools/call}: the downstream and exactly what will be forwarded to it. */
    private record ToolCall(DownstreamClient client, String toolName, JsonNode arguments, JsonNode meta) {}

    /**
     * Forwards {@code name} (rewritten to the downstream's own tool name), {@code arguments} and
     * {@code _meta} exactly as parsed, except {@code _meta.progressToken}, which never reaches a
     * downstream; no other params field is forwarded. The answer is the downstream's, under the
     * agent's id.
     */
    private JsonRpcMessage callTool(Request r) {
        try {
            ToolCall call = resolveCall(r);
            return toAgent(r, call.client().callTool(call.toolName(), call.arguments(), call.meta()));
        } catch (Rejection e) {
            return e.error;
        }
    }

    /** Validates params and resolves the tool; a refusal carries the JSON-RPC error (HTTP 200). */
    private ToolCall resolveCall(Request r) throws Rejection {
        JsonNode params = r.params();
        if (params == null || !params.isObject()) throw invalidParams(r, "Invalid params: params must be an object");
        JsonNode name = params.get("name");
        if (name == null || !name.isString()) throw invalidParams(r, "Invalid params: name must be a string");
        JsonNode arguments = params.get("arguments");
        if (arguments != null && !arguments.isObject()) throw invalidParams(r, "Invalid params: arguments must be an object");
        JsonNode meta = params.get("_meta");
        if (meta != null && !meta.isObject()) throw invalidParams(r, "Invalid params: _meta must be an object");

        Optional<Route> route = catalog.resolve(name.asString());
        if (route.isEmpty()) {
            log.debug("tools/call for unknown tool {}", safe(name.asString()));
            throw invalidParams(r, "Unknown tool");
        }
        Optional<DownstreamClient> client = registry.get(route.get().serverId());
        if (client.isEmpty()) throw new Rejection(HttpStatus.OK, r.id(), DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
        return new ToolCall(client.get(), route.get().toolName(), arguments, meta);
    }

    /** The downstream's answer under the agent's id. */
    private static JsonRpcMessage toAgent(Request r, JsonRpcMessage answer) {
        return switch (answer) {
            case Response ok -> new Response(r.id(), ok.result());
            case ErrorResponse err -> new ErrorResponse(r.id(), err.code(), err.message(), err.data());
            // Transports only complete with responses; fail closed if that ever breaks.
            default -> error(r.id(), DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
        };
    }

    private static boolean hasProgressToken(Request r) {
        JsonNode params = r.params();
        JsonNode meta = params != null && params.isObject() ? params.get("_meta") : null;
        return meta != null && meta.isObject() && DownstreamClient.isProgressToken(meta.get("progressToken"));
    }

    /**
     * Answers a {@code tools/call} that asked for progress with an event stream on this request's own
     * (virtual) thread: progress events as the downstream sends them, then the response, then the end
     * of the stream. The call runs on another virtual thread; the transport hands progress to a
     * {@link ProgressRelay} without blocking. Invalid calls are still answered as plain JSON.
     */
    private ResponseEntity<byte[]> streamToolCall(Request r, HttpServletResponse response) {
        ToolCall call;
        try {
            call = resolveCall(r);
        } catch (Rejection e) {
            return reply(e.status, e.error, null);
        }
        ProgressRelay relay = new ProgressRelay();
        Thread.ofVirtual().name("mcp-tool-call").start(() -> {
            // relay.next() blocks the response thread until finish(): it must run on every path,
            // Errors included, or the agent's stream hangs.
            JsonRpcMessage answer = error(r.id(), DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
            try {
                answer = toAgent(r, call.client().callTool(call.toolName(), call.arguments(), call.meta(), relay::progress));
            } catch (RuntimeException e) {
                log.warn("tools/call to downstream {} failed", call.client().serverId(), e);
            } catch (Error e) {
                log.error("tools/call to downstream {} failed", call.client().serverId(), e);
                throw e;
            } finally {
                relay.finish(answer);
            }
        });
        response.setStatus(HttpStatus.OK.value());
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
        try {
            OutputStream out = response.getOutputStream();
            JsonRpcMessage event;
            do {
                event = relay.next();
                out.write(sseEvent(event));
                out.flush();
            } while (event instanceof Notification);
        } catch (IOException e) {
            log.debug("agent closed a tool call's event stream: {}", e.toString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null; // written directly
    }

    /** One SSE event; the codec writes single-line JSON, so the payload cannot add SSE fields. */
    private byte[] sseEvent(JsonRpcMessage m) {
        return ("event: message\ndata: " + codec.write(m) + "\n\n").getBytes(StandardCharsets.UTF_8);
    }

    /**
     * Progress for one call, handed over by the transport thread without blocking. Bounded twice:
     * at most {@value #MAX_RELAYED_PROGRESS} events are relayed per call, and at most
     * {@value #PROGRESS_BUFFER} wait for a slow agent (more are dropped; progress is advisory). The
     * final answer is never dropped, and progress after it is.
     */
    static final class ProgressRelay {
        static final int PROGRESS_BUFFER = 256;
        private final BlockingQueue<JsonRpcMessage> queue = new LinkedBlockingQueue<>();
        private int relayed; // guarded by this
        private boolean finished; // guarded by this

        synchronized void progress(Notification n) {
            if (finished || relayed >= MAX_RELAYED_PROGRESS || queue.size() >= PROGRESS_BUFFER) {
                log.debug("progress event dropped (finished, cap reached or agent too slow)");
                return;
            }
            relayed++;
            queue.add(n);
        }

        synchronized void finish(JsonRpcMessage answer) {
            finished = true;
            queue.add(answer);
        }

        JsonRpcMessage next() throws InterruptedException {
            return queue.take();
        }
    }

    private static Rejection invalidParams(Request r, String message) {
        return new Rejection(HttpStatus.OK, r.id(), INVALID_PARAMS, message);
    }

    // ---- framing checks --------------------------------------------------------------------------

    private static void requireJsonContentType(HttpServletRequest request) throws Rejection {
        String contentType = request.getContentType();
        boolean json;
        try {
            json = contentType != null && MediaType.APPLICATION_JSON.equalsTypeAndSubtype(MediaType.parseMediaType(contentType));
        } catch (InvalidMediaTypeException e) {
            json = false;
        }
        if (!json) {
            throw new Rejection(HttpStatus.UNSUPPORTED_MEDIA_TYPE, null, INVALID_REQUEST, "Content-Type must be application/json");
        }
    }

    /** Streamable HTTP: the agent must accept JSON or an event stream; wildcards alone do not count. */
    private static void requireAcceptable(HttpServletRequest request) throws Rejection {
        List<String> values = Collections.list(request.getHeaders(HttpHeaders.ACCEPT));
        boolean ok = false;
        try {
            for (MediaType type : MediaType.parseMediaTypes(values)) {
                if (type.getQualityValue() > 0
                        && (MediaType.APPLICATION_JSON.equalsTypeAndSubtype(type)
                                || MediaType.TEXT_EVENT_STREAM.equalsTypeAndSubtype(type))) {
                    ok = true;
                }
            }
        } catch (InvalidMediaTypeException e) {
            ok = false;
        }
        if (!ok) {
            throw new Rejection(HttpStatus.NOT_ACCEPTABLE, null, INVALID_REQUEST,
                    "Accept must include application/json or text/event-stream");
        }
    }

    /** Whether {@code text/event-stream} is acceptable (q > 0); wildcards alone do not count. */
    private static boolean acceptsEventStream(HttpServletRequest request) {
        try {
            for (MediaType type : MediaType.parseMediaTypes(Collections.list(request.getHeaders(HttpHeaders.ACCEPT)))) {
                if (type.getQualityValue() > 0 && MediaType.TEXT_EVENT_STREAM.equalsTypeAndSubtype(type)) return true;
            }
        } catch (InvalidMediaTypeException e) {
            return false;
        }
        return false;
    }

    /** Reads at most {@value #MAX_BODY_BYTES} bytes; anything longer is refused without buffering it. */
    private static byte[] readBody(HttpServletRequest request) throws Rejection {
        if (request.getContentLengthLong() > MAX_BODY_BYTES) throw tooLarge();
        byte[] body;
        try (InputStream in = request.getInputStream()) {
            body = in.readNBytes(MAX_BODY_BYTES + 1);
        } catch (IOException e) {
            throw new Rejection(HttpStatus.BAD_REQUEST, null, PARSE_ERROR, "Parse error");
        }
        if (body.length > MAX_BODY_BYTES) throw tooLarge();
        return body;
    }

    private static Rejection tooLarge() {
        return new Rejection(HttpStatus.CONTENT_TOO_LARGE, null, INVALID_REQUEST, "Request body exceeds 1 MiB");
    }

    private JsonRpcMessage parse(byte[] body) throws Rejection {
        String text;
        try {
            // Strict: malformed UTF-8 is a parse error, not silently replaced characters.
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(body))
                    .toString();
        } catch (CharacterCodingException e) {
            throw new Rejection(HttpStatus.BAD_REQUEST, null, PARSE_ERROR, "Parse error");
        }
        try {
            return codec.parse(text);
        } catch (JsonRpcException e) {
            throw new Rejection(HttpStatus.BAD_REQUEST, e.id(), e.code(), e.getMessage());
        }
    }

    /** Absent is allowed (MCP falls back to the negotiated version); anything but ours is refused. */
    private static void requireSupportedProtocolHeader(HttpServletRequest request, JsonNode id) throws Rejection {
        Optional<String> version = singleHeader(request, PROTOCOL_HEADER, id);
        if (version.isPresent() && !PROTOCOL_VERSION.equals(version.get())) {
            throw new Rejection(HttpStatus.BAD_REQUEST, id, INVALID_REQUEST, "Unsupported MCP-Protocol-Version");
        }
    }

    private static Optional<String> singleHeader(HttpServletRequest request, String name, JsonNode id) throws Rejection {
        List<String> values = Collections.list(request.getHeaders(name));
        if (values.size() > 1) {
            throw new Rejection(HttpStatus.BAD_REQUEST, id, INVALID_REQUEST, "Duplicate " + name + " header");
        }
        return values.stream().findFirst();
    }

    /**
     * The caller's live session named by the header. Unknown, ended and foreign ids all take this one
     * path to the same 404, so a response cannot tell another principal's session from no session.
     */
    private McpSession requireLiveSession(Optional<String> sessionId, JsonNode id, CallerIdentity caller)
            throws Rejection {
        if (sessionId.isEmpty()) {
            throw new Rejection(HttpStatus.BAD_REQUEST, id, INVALID_REQUEST, "Missing Mcp-Session-Id header");
        }
        return sessions.findOwned(sessionId.get(), caller)
                .orElseThrow(() -> new Rejection(HttpStatus.NOT_FOUND, id, INVALID_REQUEST, "Session not found"));
    }

    /**
     * The authenticated caller. The security chain admits nothing else to {@code /mcp}; should that
     * ever break, this fails the request (500) rather than serving a session without an owner check.
     */
    private static CallerIdentity caller() {
        if (SecurityContextHolder.getContext().getAuthentication() instanceof CallerAuthentication auth) {
            return auth.caller();
        }
        throw new IllegalStateException("no authenticated caller on /mcp");
    }

    // ---- output ----------------------------------------------------------------------------------

    private ResponseEntity<byte[]> reply(HttpStatus status, JsonRpcMessage message, String newSessionId) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (newSessionId != null) builder.header(SESSION_HEADER, newSessionId);
        return builder.body(codec.write(message).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeDirectly(HttpServletResponse response, ResponseEntity<byte[]> entity) throws IOException {
        response.setStatus(entity.getStatusCode().value());
        entity.getHeaders().forEach((name, values) -> values.forEach(v -> response.addHeader(name, v)));
        response.getOutputStream().write(entity.getBody());
    }

    private static String kind(JsonRpcMessage m) {
        return switch (m) {
            case Request r -> "request";
            case Notification n -> "notification";
            case Response r -> "response";
            case ErrorResponse e -> "error response";
        };
    }

    private static String methodOf(JsonRpcMessage m) {
        return switch (m) {
            case Request r -> r.method();
            case Notification n -> n.method();
            default -> "-";
        };
    }

    /** Agent-supplied text for logs: control characters (CR/LF and line separators) replaced, length capped. */
    static String safe(String s) {
        if (s == null) return "null";
        StringBuilder out = new StringBuilder(Math.min(s.length(), 128));
        for (int i = 0; i < s.length() && out.length() < 128; i++) {
            char c = s.charAt(i);
            out.append(Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? '_' : c);
        }
        return out.toString();
    }
}
