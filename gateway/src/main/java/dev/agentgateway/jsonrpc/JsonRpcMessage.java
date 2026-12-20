package dev.agentgateway.jsonrpc;

import tools.jackson.databind.JsonNode;

/** A single JSON-RPC 2.0 message. Batches are not modelled: MCP 2025-11-25 forbids them. */
public sealed interface JsonRpcMessage {

    /** {@code id} is the original string or number node, kept as-is so it round-trips exactly. */
    record Request(JsonNode id, String method, JsonNode params) implements JsonRpcMessage {}

    record Notification(String method, JsonNode params) implements JsonRpcMessage {}

    record Response(JsonNode id, JsonNode result) implements JsonRpcMessage {}

    /** {@code id} is null (Java null) only when the failed request's id could not be determined. */
    record ErrorResponse(JsonNode id, int code, String message, JsonNode data) implements JsonRpcMessage {}
}
