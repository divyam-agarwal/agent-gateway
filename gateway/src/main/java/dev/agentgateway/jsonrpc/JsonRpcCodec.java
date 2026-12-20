package dev.agentgateway.jsonrpc;

import static dev.agentgateway.jsonrpc.GatewayErrors.INVALID_REQUEST;
import static dev.agentgateway.jsonrpc.GatewayErrors.PARSE_ERROR;

import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Strict JSON-RPC 2.0 parser/writer. Anything ambiguous is rejected rather than interpreted, because
 * what this parser accepts is what the gateway authorizes and forwards. Duplicate keys and trailing
 * tokens are rejected so two parsers cannot read the same bytes differently, and numbers are kept
 * value-exact (BigDecimal for fractions; the textual form may differ, e.g. 1E-7) so the value
 * forwarded is the value that was parsed.
 */
public final class JsonRpcCodec {
    private static final JsonMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            // Numbers must survive parse/write value-exact (the textual form may differ, e.g. 1E-7):
            // a double would round 1.10000000000000000001 to 1.1, so the value forwarded would
            // differ from the one authorized. Integers already use
            // the smallest exact type (int, long, BigInteger); BigInteger is not forced so that ids
            // stay IntNode/LongNode.
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .build();

    public JsonRpcMessage parse(String json) throws JsonRpcException {
        JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JacksonException | IllegalArgumentException e) {
            throw new JsonRpcException(PARSE_ERROR, "Parse error", null);
        }
        if (root == null || root.isMissingNode()) {
            throw new JsonRpcException(PARSE_ERROR, "Parse error", null);
        }
        if (!root.isObject()) {
            throw invalid("Invalid request: message must be a JSON object (batches are not supported)", null);
        }
        // Best-effort id for error replies; only a valid string/number id is echoed.
        JsonNode idNode = root.get("id");
        JsonNode knownId = isValidId(idNode) ? idNode : null;

        if (!root.has("jsonrpc") || !root.get("jsonrpc").isString() || !"2.0".equals(root.get("jsonrpc").asString())) {
            throw invalid("Invalid request: jsonrpc must be \"2.0\"", knownId);
        }
        boolean hasMethod = root.has("method");
        boolean hasResult = root.has("result");
        boolean hasError = root.has("error");
        boolean hasId = root.has("id");

        if (hasMethod) {
            if (hasResult || hasError) {
                throw invalid("Invalid request: method cannot be combined with result or error", knownId);
            }
            JsonNode method = root.get("method");
            if (!method.isString()) {
                throw invalid("Invalid request: method must be a string", knownId);
            }
            JsonNode params = root.get("params");
            if (params != null && !params.isObject() && !params.isArray()) {
                throw invalid("Invalid request: params must be an object or array", knownId);
            }
            if (hasId) {
                if (knownId == null) {
                    throw invalid("Invalid request: id must be a string or integer", null);
                }
                return new Request(idNode, method.asString(), params);
            }
            return new Notification(method.asString(), params);
        }
        if (hasResult && hasError) {
            throw invalid("Invalid response: both result and error present", knownId);
        }
        if (hasResult) {
            if (knownId == null) {
                throw invalid("Invalid response: id must be a string or integer", null);
            }
            return new Response(idNode, root.get("result"));
        }
        if (hasError) {
            // An error response may carry a null id (the request id was undeterminable).
            if (hasId && !idNode.isNull() && knownId == null) {
                throw invalid("Invalid error response: id must be a string, integer or null", null);
            }
            JsonNode error = root.get("error");
            if (!error.isObject()
                    || !error.has("code") || !error.get("code").isInt()
                    || !error.has("message") || !error.get("message").isString()) {
                throw invalid("Invalid error response: error needs integer code and string message", knownId);
            }
            return new ErrorResponse(knownId, error.get("code").intValue(), error.get("message").asString(), error.get("data"));
        }
        throw invalid("Invalid request: not a request, notification or response", knownId);
    }

    public String write(JsonRpcMessage m) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("jsonrpc", "2.0");
        switch (m) {
            case Request r -> {
                o.set("id", r.id());
                o.put("method", r.method());
                if (r.params() != null) o.set("params", r.params());
            }
            case Notification n -> {
                o.put("method", n.method());
                if (n.params() != null) o.set("params", n.params());
            }
            case Response r -> {
                o.set("id", r.id());
                o.set("result", r.result());
            }
            case ErrorResponse e -> {
                o.set("id", e.id() == null ? MAPPER.nullNode() : e.id());
                ObjectNode err = o.putObject("error");
                err.put("code", e.code());
                err.put("message", e.message());
                if (e.data() != null) err.set("data", e.data());
            }
        }
        return MAPPER.writeValueAsString(o);
    }

    private static boolean isValidId(JsonNode id) {
        return id != null && (id.isString() || id.isIntegralNumber());
    }

    private static JsonRpcException invalid(String message, JsonNode id) {
        return new JsonRpcException(INVALID_REQUEST, message, id);
    }
}
