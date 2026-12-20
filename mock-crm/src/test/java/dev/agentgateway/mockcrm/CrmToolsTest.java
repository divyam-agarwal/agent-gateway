package dev.agentgateway.mockcrm;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class CrmToolsTest {

    @LocalServerPort
    int port;

    McpSyncClient client;

    @BeforeEach
    void connect() {
        client = McpClient.sync(
                        HttpClientStreamableHttpTransport.builder("http://localhost:" + port)
                                .endpoint("/mcp")
                                .build())
                .build();
        client.initialize();
    }

    @AfterEach
    void close() {
        client.closeGracefully();
    }

    @Test
    void listsExactlyThreeTools() {
        assertThat(client.listTools().tools()).extracting(McpSchema.Tool::name)
                .containsExactlyInAnyOrder("get_deal", "update_deal", "refund");
    }

    @Test
    void getDealReturnsSeedData() {
        McpSchema.CallToolResult r = call("get_deal", Map.of("dealId", "D-200"));
        assertThat(r.isError()).isNotEqualTo(true);
        assertThat(text(r)).contains("\"customer\":\"Globex\"").contains("\"stage\":\"prospect\"");
    }

    @Test
    void updateDealChangesStage() {
        call("update_deal", Map.of("dealId", "D-100", "stage", "won"));
        assertThat(text(call("get_deal", Map.of("dealId", "D-100")))).contains("\"stage\":\"won\"");
    }

    @Test
    void invalidStageIsToolErrorAndLeavesDealUnchanged() {
        McpSchema.CallToolResult r = call("update_deal", Map.of("dealId", "D-200", "stage", "bogus"));
        assertThat(r.isError()).isTrue();
        assertThat(text(call("get_deal", Map.of("dealId", "D-200")))).contains("\"stage\":\"prospect\"");
    }

    @Test
    void unknownDealIsToolError() {
        assertThat(call("get_deal", Map.of("dealId", "D-999")).isError()).isTrue();
        assertThat(call("update_deal", Map.of("dealId", "D-999", "stage", "won")).isError()).isTrue();
    }

    @Test
    void refundReturnsId() {
        String body = text(call("refund", Map.of("orderId", "O-1", "amountUsd", 150)));
        assertThat(body).contains("\"refundId\":\"R-").contains("\"orderId\":\"O-1\"").contains("\"amountUsd\":150");
    }

    @Test
    void refundIdsAreUnique() {
        String a = text(call("refund", Map.of("orderId", "O-2", "amountUsd", 1)));
        String b = text(call("refund", Map.of("orderId", "O-2", "amountUsd", 1)));
        assertThat(a).isNotEqualTo(b);
    }

    @Test
    void negativeOrZeroRefundIsToolError() {
        assertThat(call("refund", Map.of("orderId", "O-1", "amountUsd", -5)).isError()).isTrue();
        assertThat(call("refund", Map.of("orderId", "O-1", "amountUsd", 0)).isError()).isTrue();
    }

    @Test
    void unknownOrderAndMalformedAmountAreToolErrors() {
        assertThat(call("refund", Map.of("orderId", "O-404", "amountUsd", 10)).isError()).isTrue();
        assertThat(call("refund", Map.of("orderId", "O-1", "amountUsd", "ten")).isError()).isTrue();
        assertThat(call("refund", Map.of("orderId", "O-1")).isError()).isTrue();
    }

    @Test
    void missingOrNonStringIdsAndStageAreToolErrors() {
        assertThat(call("get_deal", Map.of()).isError()).isTrue();
        assertThat(call("get_deal", Map.of("dealId", 42)).isError()).isTrue();
        assertThat(call("update_deal", Map.of("stage", "won")).isError()).isTrue();
        assertThat(call("update_deal", Map.of("dealId", "D-200")).isError()).isTrue();
        assertThat(call("update_deal", Map.of("dealId", "D-200", "stage", 7)).isError()).isTrue();
        assertThat(call("refund", Map.of("amountUsd", 10)).isError()).isTrue();
        assertThat(call("refund", Map.of("orderId", 1, "amountUsd", 10)).isError()).isTrue();
    }

    private McpSchema.CallToolResult call(String tool, Map<String, Object> args) {
        return client.callTool(new McpSchema.CallToolRequest(tool, args));
    }

    private static String text(McpSchema.CallToolResult r) {
        List<McpSchema.Content> content = r.content();
        return ((McpSchema.TextContent) content.get(0)).text();
    }
}
