package live.tomato.support;

import java.time.*;
import java.util.*;
import live.tomato.orders.*;
import org.springframework.jdbc.core.JdbcTemplate;

final class SupportTools {
    static final List<String> NAMES = List.of("get_order_status", "get_dispatch_attempts", "get_live_eta",
            "classify_delay_reason");

    record Attempts(int total, int expired, int pending) {}
    record Reason(String code, String explanation) {}

    private final Order order;
    private final JdbcTemplate db;
    private final Map<String,Object> results = new LinkedHashMap<>();

    SupportTools(Order order, JdbcTemplate db) {
        this.order = order;
        this.db = db;
    }

    UUID orderId() {
        return order.id();
    }

    Object call(String name, UUID id) {
        if (!order.id().equals(id) || !NAMES.contains(name)) {
            throw new IllegalArgumentException("Invalid support tool request");
        }
        if (!results.containsKey(name)) {
            Object result = switch (name) {
                case "get_order_status" -> get_order_status(id);
                case "get_dispatch_attempts" -> get_dispatch_attempts(id);
                case "get_live_eta" -> get_live_eta(id);
                case "classify_delay_reason" -> classify_delay_reason(id);
                default -> throw new IllegalArgumentException("Unknown tool");
            };
            results.put(name, result);
        }
        return results.get(name);
    }

    private Map<String,Object> get_order_status(UUID id) {
        return Map.of("order_id", id, "status", order.status(), "payment_status", order.paymentStatus());
    }

    private Attempts get_dispatch_attempts(UUID id) {
        return db.queryForObject("""
                SELECT count(*),
                       count(*) FILTER (WHERE status='EXPIRED' OR (status='PENDING' AND expires_at<=now())),
                       count(*) FILTER (WHERE status='PENDING' AND expires_at>now())
                FROM dispatch_offers WHERE order_id=?
                """, (row, index) -> new Attempts(row.getInt(1), row.getInt(2), row.getInt(3)), id);
    }

    private Map<String,Object> get_live_eta(UUID id) {
        return Map.of("order_id", id, "eta_seconds", order.etaSeconds());
    }

    private Reason classify_delay_reason(UUID id) {
        var attempts = (Attempts) call("get_dispatch_attempts", id);
        Reason reason = classify(attempts, Instant.now());
        db.update("""
                INSERT INTO ops_delay_classifications(id,order_id,reason_code,explanation,classified_at)
                VALUES (?,?,?,?,clock_timestamp())
                """, UUID.randomUUID(), id, reason.code(), reason.explanation());
        return reason;
    }

    private Reason classify(Attempts attempts, Instant now) {
        if (!order.status().terminal()) {
            if ("PENDING".equals(order.paymentStatus())) {
                return new Reason("PAYMENT_PENDING", "Payment has not been confirmed.");
            }
            Instant kitchenStart = order.status() == Status.ACCEPTED ? order.acceptedAt() : order.placedAt();
            if ((order.status() == Status.ACCEPTED || order.status() == Status.PLACED)
                    && kitchenStart != null && kitchenStart.plusSeconds(900).isBefore(now)) {
                return new Reason("KITCHEN_DELAY", "The order has been awaiting acceptance or preparation for over 15 minutes.");
            }
            if (order.status() == Status.READY && order.assignedRiderId() == null) {
                if (attempts.expired() > 0) {
                    return new Reason("RIDER_OFFERS_TIMED_OUT", "At least one rider offer expired before acceptance.");
                }
                if (attempts.pending() == 0) {
                    return new Reason("NO_RIDERS_NEARBY", "Dispatch has no active rider offer or assignment.");
                }
            }
            if (order.status() == Status.PICKED_UP && order.pickedUpAt() != null
                    && order.pickedUpAt().plusSeconds(1800).isBefore(now)) {
                return new Reason("IN_TRANSIT_DELAY", "The order was picked up more than 30 minutes ago.");
            }
        }
        return new Reason("ON_TIME", "No current delay was detected.");
    }

    List<String> called() {
        return List.copyOf(results.keySet());
    }

    Reason reason() {
        return (Reason) call("classify_delay_reason", order.id());
    }

    String answer(List<String> sections) {
        NAMES.forEach(name -> call(name, order.id()));
        var attempts = (Attempts) results.get("get_dispatch_attempts");
        var facts = Map.of(
                "status", "Order status is " + order.status() + ". Payment is " + order.paymentStatus() + ".",
                "eta", "Estimated time remaining is " + order.etaSeconds() + " seconds.",
                "dispatch", "Dispatch sent " + attempts.total() + " rider offers. " + attempts.expired() + " expired.",
                "delay", reason().explanation());
        var ordered = new LinkedHashSet<>(sections);
        ordered.addAll(List.of("status", "eta", "delay", "dispatch"));
        return String.join(" ", ordered.stream().filter(facts::containsKey).map(facts::get).toList());
    }
}
