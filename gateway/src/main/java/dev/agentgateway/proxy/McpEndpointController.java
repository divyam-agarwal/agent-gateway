package dev.agentgateway.proxy;

import static dev.agentgateway.jsonrpc.GatewayErrors.DOWNSTREAM_UNAVAILABLE;
import static dev.agentgateway.jsonrpc.GatewayErrors.INVALID_PARAMS;
import static dev.agentgateway.jsonrpc.GatewayErrors.INVALID_REQUEST;
import static dev.agentgateway.jsonrpc.GatewayErrors.METHOD_NOT_PERMITTED;
import static dev.agentgateway.jsonrpc.GatewayErrors.PARSE_ERROR;
import static dev.agentgateway.jsonrpc.GatewayErrors.error;

import dev.agentgateway.downstream.DownstreamClient;
import dev.agentgateway.downstream.DownstreamRegistry;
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
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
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
 */
@RestController
public class McpEndpointController {
    private static final Logger log = LoggerFactory.getLogger(McpEndpointController.class);

    static final String PROTOCOL_VERSION = "2025-11-25";
    static final String SERVER_NAME = "agent-gateway";
    static final String SERVER_VERSION = "0.1.0";
    static final int MAX_BODY_BYTES = 1_048_576;
    private static final String SESSION_HEADER = "Mcp-Session-Id";
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";
    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;

    private final JsonRpcCodec codec = new JsonRpcCodec();
    private final SessionManager sessions;
    private final ToolCatalog catalog;
    private final DownstreamRegistry registry;

    public McpEndpointController(SessionManager sessions, ToolCatalog catalog, DownstreamRegistry registry) {
        this.sessions = sessions;
        this.catalog = catalog;
        this.registry = registry;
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
    public ResponseEntity<byte[]> post(HttpServletRequest request) {
        try {
            requireJsonContentType(request);
            requireAcceptable(request);
            JsonRpcMessage message = parse(readBody(request));
            JsonNode id = message instanceof Request r ? r.id() : null;
            requireSupportedProtocolHeader(request, id);
            Optional<String> sessionId = singleHeader(request, SESSION_HEADER, id);
            Verdict verdict = MethodVerdicts.forAgentMessage(message);
            log.debug("agent {} {}: verdict {}", kind(message), safe(methodOf(message)), verdict);

            if (message instanceof Request r && "initialize".equals(r.method())) {
                return initialize(r, sessionId);
            }
            requireLiveSession(sessionId, id);
            return dispatch(message, verdict);
        } catch (Rejection e) {
            return reply(e.status, e.error, null);
        }
    }

    @DeleteMapping("/mcp")
    public ResponseEntity<byte[]> delete(HttpServletRequest request) {
        try {
            requireSupportedProtocolHeader(request, null);
            Optional<String> sessionId = singleHeader(request, SESSION_HEADER, null);
            McpSession session = requireLiveSession(sessionId, null);
            sessions.terminate(session.id());
            return ResponseEntity.noContent().build();
        } catch (Rejection e) {
            return reply(e.status, e.error, null);
        }
    }

    // ---- per-verdict handling --------------------------------------------------------------------

    private ResponseEntity<byte[]> initialize(Request r, Optional<String> sessionId) throws Rejection {
        if (sessionId.isPresent()) {
            requireLiveSession(sessionId, r.id()); // unknown id ⇒ 404 like any other request
            throw new Rejection(HttpStatus.BAD_REQUEST, r.id(), INVALID_REQUEST, "Session is already initialized");
        }
        McpSession session;
        try {
            // Whatever version the agent asked for, we answer with the one we support (MCP lifecycle).
            session = sessions.create(PROTOCOL_VERSION);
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

    /**
     * Forwards {@code name} (rewritten to the downstream's own tool name), {@code arguments} and
     * {@code _meta} exactly as parsed; no other params field is forwarded. The answer is the
     * downstream's, under the agent's id.
     */
    private JsonRpcMessage callTool(Request r) {
        JsonNode params = r.params();
        if (params == null || !params.isObject()) return invalidParams(r, "Invalid params: params must be an object");
        JsonNode name = params.get("name");
        if (name == null || !name.isString()) return invalidParams(r, "Invalid params: name must be a string");
        JsonNode arguments = params.get("arguments");
        if (arguments != null && !arguments.isObject()) return invalidParams(r, "Invalid params: arguments must be an object");
        JsonNode meta = params.get("_meta");
        if (meta != null && !meta.isObject()) return invalidParams(r, "Invalid params: _meta must be an object");

        Optional<Route> route = catalog.resolve(name.asString());
        if (route.isEmpty()) {
            log.debug("tools/call for unknown tool {}", safe(name.asString()));
            return invalidParams(r, "Unknown tool");
        }
        Optional<DownstreamClient> client = registry.get(route.get().serverId());
        if (client.isEmpty()) return error(r.id(), DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");

        JsonRpcMessage answer = client.get().callTool(route.get().toolName(), arguments, meta);
        return switch (answer) {
            case Response ok -> new Response(r.id(), ok.result());
            case ErrorResponse err -> new ErrorResponse(r.id(), err.code(), err.message(), err.data());
            // Transports only complete with responses; fail closed if that ever breaks.
            default -> error(r.id(), DOWNSTREAM_UNAVAILABLE, "Downstream unavailable");
        };
    }

    private static ErrorResponse invalidParams(Request r, String message) {
        return error(r.id(), INVALID_PARAMS, message);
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

    private McpSession requireLiveSession(Optional<String> sessionId, JsonNode id) throws Rejection {
        if (sessionId.isEmpty()) {
            throw new Rejection(HttpStatus.BAD_REQUEST, id, INVALID_REQUEST, "Missing Mcp-Session-Id header");
        }
        return sessions.find(sessionId.get())
                .orElseThrow(() -> new Rejection(HttpStatus.NOT_FOUND, id, INVALID_REQUEST, "Session not found"));
    }

    // ---- output ----------------------------------------------------------------------------------

    private ResponseEntity<byte[]> reply(HttpStatus status, JsonRpcMessage message, String newSessionId) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON);
        if (newSessionId != null) builder.header(SESSION_HEADER, newSessionId);
        return builder.body(codec.write(message).getBytes(StandardCharsets.UTF_8));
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
