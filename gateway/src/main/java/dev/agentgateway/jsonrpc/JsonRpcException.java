package dev.agentgateway.jsonrpc;

import tools.jackson.databind.JsonNode;

/** Thrown when an inbound message cannot be accepted. Carries the request id if it could be read. */
public class JsonRpcException extends Exception {
    private final int code;
    private final JsonNode id;

    public JsonRpcException(int code, String message, JsonNode id) {
        super(message);
        this.code = code;
        this.id = id;
    }

    public int code() {
        return code;
    }

    /** The request id, or null when unknown. */
    public JsonNode id() {
        return id;
    }
}
