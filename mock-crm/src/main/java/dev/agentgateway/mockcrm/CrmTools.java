package dev.agentgateway.mockcrm;

import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/** The three CRM tools. Domain failures are tool results with isError=true, never protocol errors. */
@Component
public class CrmTools {

    private final CrmData data;
    private final JsonMapper json;

    public CrmTools(CrmData data, JsonMapper json) {
        this.data = data;
        this.json = json;
    }

    public List<SyncToolSpecification> specifications() {
        return List.of(
                spec("get_deal", "Fetch a deal by id.",
                        schema(Map.of("dealId", Map.of("type", "string")), List.of("dealId")),
                        this::getDeal),
                spec("update_deal", "Move a deal to a new stage.",
                        schema(Map.of(
                                        "dealId", Map.of("type", "string"),
                                        "stage", Map.of("type", "string", "enum", CrmData.STAGES)),
                                List.of("dealId", "stage")),
                        this::updateDeal),
                spec("refund", "Refund an order (amountUsd must be > 0).",
                        schema(Map.of(
                                        "orderId", Map.of("type", "string"),
                                        "amountUsd", Map.of("type", "number", "exclusiveMinimum", 0)),
                                List.of("orderId", "amountUsd")),
                        this::refund));
    }

    CallToolResult getDeal(Map<String, Object> args) {
        String dealId = string(args, "dealId");
        if (dealId == null) {
            return error("dealId must be a string");
        }
        return data.deal(dealId).map(this::ok).orElseGet(() -> error("unknown dealId"));
    }

    CallToolResult updateDeal(Map<String, Object> args) {
        String dealId = string(args, "dealId");
        if (dealId == null) {
            return error("dealId must be a string");
        }
        String stage = string(args, "stage");
        if (stage == null || !CrmData.STAGES.contains(stage)) {
            return error("invalid stage; expected one of " + CrmData.STAGES);
        }
        return data.updateStage(dealId, stage).map(this::ok).orElseGet(() -> error("unknown dealId"));
    }

    CallToolResult refund(Map<String, Object> args) {
        if (!(args.get("amountUsd") instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue() <= 0) {
            return error("amountUsd must be a number greater than 0");
        }
        String orderId = string(args, "orderId");
        if (orderId == null) {
            return error("orderId must be a string");
        }
        return data.refund(orderId, n.doubleValue()).map(r -> ok(refundBody(r)))
                .orElseGet(() -> error("unknown orderId"));
    }

    /** Renders whole-dollar amounts without a trailing ".0" so 150 stays 150. */
    private Map<String, Object> refundBody(CrmData.Refund r) {
        Object amount = r.amountUsd() == Math.rint(r.amountUsd()) ? (Object) (long) r.amountUsd() : r.amountUsd();
        return Map.of("refundId", r.refundId(), "orderId", r.orderId(), "amountUsd", amount);
    }

    private static String string(Map<String, Object> args, String key) {
        return args.get(key) instanceof String s ? s : null;
    }

    private CallToolResult ok(Object body) {
        return CallToolResult.builder().addTextContent(json.writeValueAsString(body)).build();
    }

    private static CallToolResult error(String message) {
        return CallToolResult.builder().addTextContent(message).isError(true).build();
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    private static SyncToolSpecification spec(String name, String description, Map<String, Object> inputSchema,
            Function<Map<String, Object>, CallToolResult> handler) {
        return SyncToolSpecification.builder()
                .tool(McpSchema.Tool.builder(name, inputSchema).description(description).build())
                .callHandler((exchange, request) -> handler.apply(request.arguments() == null ? Map.of() : request.arguments()))
                .build();
    }
}
