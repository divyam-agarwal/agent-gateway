package dev.agentgateway.proxy;

import static dev.agentgateway.proxy.MethodVerdicts.Verdict.ACCEPT_NOTIFICATION;
import static dev.agentgateway.proxy.MethodVerdicts.Verdict.CALL_TOOL;
import static dev.agentgateway.proxy.MethodVerdicts.Verdict.DENY;
import static dev.agentgateway.proxy.MethodVerdicts.Verdict.GATEWAY_HANDLED;
import static dev.agentgateway.proxy.MethodVerdicts.Verdict.LIST_TOOLS;
import static dev.agentgateway.proxy.MethodVerdicts.forAgentMessage;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import dev.agentgateway.proxy.MethodVerdicts.Verdict;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.NullNode;

class MethodVerdictsTest {

    @ParameterizedTest
    @CsvSource({
        "initialize,GATEWAY_HANDLED", "ping,GATEWAY_HANDLED", "tools/list,LIST_TOOLS", "tools/call,CALL_TOOL",
        "resources/list,DENY", "resources/read,DENY", "prompts/get,DENY", "completion/complete,DENY",
        "logging/setLevel,DENY", "tasks/get,DENY", "x-vendor/anything,DENY", "TOOLS/CALL,DENY"
    })
    void requestVerdicts(String method, Verdict expected) {
        assertThat(forAgentMessage(new Request(IntNode.valueOf(1), method, null))).isEqualTo(expected);
    }

    @Test
    void requestWithNullMethodIsDenied() {
        assertThat(forAgentMessage(new Request(IntNode.valueOf(1), null, null))).isEqualTo(DENY);
    }

    @Test
    void notifications() {
        assertThat(forAgentMessage(new Notification("notifications/initialized", null)))
                .isEqualTo(ACCEPT_NOTIFICATION);
        assertThat(forAgentMessage(new Notification("notifications/cancelled", null)))
                .isEqualTo(ACCEPT_NOTIFICATION);
        assertThat(forAgentMessage(new Notification("notifications/roots/list_changed", null)))
                .isEqualTo(DENY);
    }

    @Test
    void notificationWithNullMethodIsDenied() {
        assertThat(forAgentMessage(new Notification(null, null))).isEqualTo(DENY);
    }

    @Test
    void responsesFromAgentAreDenied() { // gateway never sends the agent requests in M1
        assertThat(forAgentMessage(new Response(IntNode.valueOf(1), NullNode.instance))).isEqualTo(DENY);
    }

    @Test
    void nullMessageIsRejected() {
        assertThatThrownBy(() -> forAgentMessage(null)).isInstanceOf(NullPointerException.class);
    }
}
