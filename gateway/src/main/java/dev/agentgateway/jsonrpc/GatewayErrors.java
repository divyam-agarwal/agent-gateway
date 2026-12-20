package dev.agentgateway.jsonrpc;

import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import tools.jackson.databind.JsonNode;

public final class GatewayErrors {
    public static final int PARSE_ERROR = -32700;
    public static final int INVALID_REQUEST = -32600;
    public static final int METHOD_NOT_PERMITTED = -32601;
    public static final int INVALID_PARAMS = -32602;
    public static final int DOWNSTREAM_UNAVAILABLE = -32001;
    public static final int DOWNSTREAM_TIMEOUT = -32002;
    public static final int RESULT_TOO_LARGE = -32003;
    public static final int TOO_MANY_SESSIONS = -32004;
    public static final int AGENT_NOT_AUTHORIZED = -32005;

    private GatewayErrors() {}

    public static ErrorResponse error(JsonNode id, int code, String message) {
        return new ErrorResponse(id, code, message, null);
    }
}
