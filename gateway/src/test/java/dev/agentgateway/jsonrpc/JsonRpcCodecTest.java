package dev.agentgateway.jsonrpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.agentgateway.jsonrpc.JsonRpcMessage.ErrorResponse;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Notification;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Request;
import dev.agentgateway.jsonrpc.JsonRpcMessage.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.IntNode;
import tools.jackson.databind.node.StringNode;

class JsonRpcCodecTest {
    private final JsonRpcCodec codec = new JsonRpcCodec();
    private final JsonMapper mapper = JsonMapper.builder().build();

    private void assertCode(String json, int code) {
        assertThatThrownBy(() -> codec.parse(json))
                .isInstanceOfSatisfying(JsonRpcException.class, e -> assertThat(e.code()).isEqualTo(code));
    }

    @Test void parsesRequestPreservingNumericAndStringIds() throws Exception {
        assertThat(codec.parse("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/list\"}"))
                .isEqualTo(new Request(IntNode.valueOf(7), "tools/list", null));
        assertThat(((Request) codec.parse("{\"jsonrpc\":\"2.0\",\"id\":\"a-1\",\"method\":\"ping\"}")).id().asString())
                .isEqualTo("a-1");
    }

    @Test void parsesNotificationResponseAndError() throws Exception {
        assertThat(codec.parse("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                .isEqualTo(new Notification("notifications/initialized", null));
        assertThat(codec.parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}"))
                .isEqualTo(new Response(IntNode.valueOf(1), mapper.createObjectNode()));
        ErrorResponse e = (ErrorResponse) codec.parse(
                "{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"error\":{\"code\":-32001,\"message\":\"down\"}}");
        assertThat(e.id()).isEqualTo(StringNode.valueOf("x"));
        assertThat(e.code()).isEqualTo(-32001);
        assertThat(e.message()).isEqualTo("down");
    }

    @Test void errorResponseMayHaveNullId() throws Exception {
        ErrorResponse e = (ErrorResponse) codec.parse(
                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"p\"}}");
        assertThat(e.id()).isNull();
    }

    @Test void rejectsBatchArray()        { assertCode("[{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}]", -32600); }
    @Test void rejectsNonObject()         { assertCode("\"hello\"", -32600); }
    @Test void rejectsJsonNull()          { assertCode("null", -32600); }
    @Test void rejectsWrongVersion()      { assertCode("{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"ping\"}", -32600); }
    @Test void rejectsMissingVersion()    { assertCode("{\"id\":1,\"method\":\"ping\"}", -32600); }
    @Test void rejectsNonStringMethod()   { assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":5}", -32600); }
    @Test void rejectsInvalidJson()       { assertCode("{\"jsonrpc\":", -32700); }
    @Test void rejectsEmptyInput()        { assertCode("", -32700); }
    @Test void rejectsTrailingTokens()    { assertCode("{\"jsonrpc\":\"2.0\",\"method\":\"ping\"} {}", -32700); }
    @Test void rejectsDuplicateKeys()     { assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"id\":2,\"method\":\"ping\"}", -32700); }

    @Test void rejectsNullObjectArrayAndBooleanRequestIds() {
        for (String id : new String[] {"null", "{}", "[1]", "true", "1.5"}) {
            assertCode("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"ping\"}", -32600);
        }
    }

    @Test void rejectsResultAndErrorTogether() {
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{},\"error\":{\"code\":1,\"message\":\"m\"}}", -32600);
    }

    @Test void rejectsMethodWithResult() {
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"result\":{}}", -32600);
    }

    @Test void rejectsScalarParams() {
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\",\"params\":5}", -32600);
    }

    @Test void rejectsMalformedErrorObject() {
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":{\"code\":\"x\",\"message\":\"m\"}}", -32600);
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":1,\"error\":\"boom\"}", -32600);
    }

    @Test void rejectsResponseWithNullId() {
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":null,\"result\":{}}", -32600);
    }

    @Test void rejectsObjectWithoutMethodResultOrError() {
        assertCode("{\"jsonrpc\":\"2.0\",\"id\":1}", -32600);
    }

    @Test void exceptionCarriesRequestIdWhenReadable() {
        assertThatThrownBy(() -> codec.parse("{\"jsonrpc\":\"2.0\",\"id\":\"r-9\",\"method\":5}"))
                .isInstanceOfSatisfying(JsonRpcException.class,
                        e -> assertThat(e.id()).isEqualTo(StringNode.valueOf("r-9")));
        assertThatThrownBy(() -> codec.parse("{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"ping\"}"))
                .isInstanceOfSatisfying(JsonRpcException.class, e -> assertThat(e.id()).isNull());
    }

    @Test void writeThenParseRoundTrips() throws Exception {
        var params = mapper.readTree("{\"name\":\"fs.read\",\"arguments\":{\"p\":[1,2]}}");
        JsonRpcMessage[] msgs = {
            new Request(IntNode.valueOf(7), "tools/call", params),
            new Request(StringNode.valueOf("a-1"), "ping", null),
            new Notification("notifications/initialized", null),
            new Notification("notifications/progress", params),
            new Response(StringNode.valueOf("a-1"), params),
            new ErrorResponse(IntNode.valueOf(3), -32003, "too large", params),
            new ErrorResponse(null, -32700, "Parse error", null),
        };
        for (JsonRpcMessage m : msgs) {
            assertThat(codec.parse(codec.write(m))).isEqualTo(m);
        }
    }

    @Test void gatewayErrorHelperBuildsErrorResponse() {
        assertThat(GatewayErrors.error(IntNode.valueOf(2), GatewayErrors.METHOD_NOT_PERMITTED, "no"))
                .isEqualTo(new ErrorResponse(IntNode.valueOf(2), -32601, "no", null));
    }

    /** What is forwarded must be exactly what is later authorized: numbers may not be rounded in transit. */
    @Test void numbersRoundTripExactly() throws Exception {
        String json = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"arguments\":"
                + "{\"amount\":1.10000000000000000001,\"big\":123456789012345678901234567890,\"t\":1.50}}}";
        String written = codec.write(codec.parse(json));
        assertThat(written).contains("\"amount\":1.10000000000000000001")
                .contains("\"big\":123456789012345678901234567890")
                .contains("\"t\":1.50");
        assertThat(codec.parse(written)).isEqualTo(codec.parse(json));
    }

    @Test void fractionalIdIsStillRejected() { assertCode("{\"jsonrpc\":\"2.0\",\"id\":1.0,\"method\":\"ping\"}", -32600); }
}
