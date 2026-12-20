package dev.agentgateway.proxy;

import dev.agentgateway.jsonrpc.JsonRpcMessage;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Default-deny verdict table for every message an agent sends to the gateway (design §5.3).
 *
 * <p>Matching is exact and case-sensitive: no prefix or pattern matching, so a method that is not
 * listed here is refused rather than guessed at. Responses and error responses from the agent are
 * always denied, because the gateway never issues requests to the agent in M1.
 */
public final class MethodVerdicts {

    public enum Verdict { GATEWAY_HANDLED, LIST_TOOLS, CALL_TOOL, ACCEPT_NOTIFICATION, DENY }

    private static final Map<String, Verdict> REQUESTS = Map.of(
            "initialize", Verdict.GATEWAY_HANDLED,
            "ping", Verdict.GATEWAY_HANDLED,
            "tools/list", Verdict.LIST_TOOLS,
            "tools/call", Verdict.CALL_TOOL);

    private static final Set<String> ACCEPTED_NOTIFICATIONS =
            Set.of("notifications/initialized", "notifications/cancelled");

    private MethodVerdicts() {}

    public static Verdict forAgentMessage(JsonRpcMessage message) {
        Objects.requireNonNull(message, "message");
        return switch (message) {
            case JsonRpcMessage.Request request -> lookup(REQUESTS, request.method());
            case JsonRpcMessage.Notification notification ->
                    notification.method() != null && ACCEPTED_NOTIFICATIONS.contains(notification.method())
                            ? Verdict.ACCEPT_NOTIFICATION
                            : Verdict.DENY;
            case JsonRpcMessage.Response response -> Verdict.DENY;
            case JsonRpcMessage.ErrorResponse error -> Verdict.DENY;
        };
    }

    private static Verdict lookup(Map<String, Verdict> table, String method) {
        // Map.of rejects null keys with an NPE; a request with no method is simply denied.
        if (method == null) {
            return Verdict.DENY;
        }
        return table.getOrDefault(method, Verdict.DENY);
    }
}
