package dev.agentgateway.mockcrm;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.stereotype.Component;

/** In-memory CRM state. Reset on restart by design. */
@Component
public class CrmData {

    public static final List<String> STAGES = List.of("prospect", "negotiation", "won", "lost");

    public record Deal(String dealId, String customer, String stage) {}

    public record Order(String orderId, long amountUsd) {}

    public record Refund(String refundId, String orderId, double amountUsd) {}

    private final Map<String, Deal> deals = new ConcurrentHashMap<>();
    private final Map<String, Order> orders = new ConcurrentHashMap<>();
    private final AtomicLong refundSeq = new AtomicLong();

    public CrmData() {
        deals.put("D-100", new Deal("D-100", "Acme", "negotiation"));
        deals.put("D-200", new Deal("D-200", "Globex", "prospect"));
        orders.put("O-1", new Order("O-1", 150));
        orders.put("O-2", new Order("O-2", 900));
    }

    public Optional<Deal> deal(String id) {
        return Optional.ofNullable(deals.get(id));
    }

    /** Atomically sets the stage; empty if the deal does not exist. */
    public Optional<Deal> updateStage(String id, String stage) {
        return Optional.ofNullable(deals.computeIfPresent(id, (k, d) -> new Deal(d.dealId(), d.customer(), stage)));
    }

    public Optional<Refund> refund(String orderId, double amountUsd) {
        if (!orders.containsKey(orderId)) {
            return Optional.empty();
        }
        return Optional.of(new Refund("R-" + refundSeq.incrementAndGet(), orderId, amountUsd));
    }
}
