package live.tomato.orders;

import java.util.*;
import live.tomato.auth.Role;
import live.tomato.common.Conflict;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import static live.tomato.orders.Status.*;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
public class OrderService {
    private final JdbcTemplate db;
    private final OrderStore store;
    private final OrderNotifications notifications;

    public OrderService(JdbcTemplate db, OrderStore store, OrderNotifications notifications) {
        this.db = db;
        this.store = store;
        this.notifications = notifications;
    }

    @Transactional
    public Order place(Actor actor, String key, Placement request) {
        UUID id = UUID.randomUUID();
        int rows = db.update("""
                INSERT INTO orders(id,customer_id,restaurant_id,idempotency_key,status,total,pickup_lat,pickup_lng,
                                   dropoff_lat,dropoff_lng,items_json,placed_at,updated_at)
                SELECT ?,?,id,?,'PLACED',?,lat,lng,coalesce(?,lat + CASE WHEN lat > 89.99 THEN -0.005 ELSE 0.005 END),
                       coalesce(?,lng),?::jsonb,now(),now()
                FROM restaurants WHERE id=?
                """, id, actor.user(), key, request.amount(), request.lat(), request.lng(),
                request.items() == null ? "[]" : request.items().toString(), request.restaurant());
        if (rows == 0) {
            throw new ResponseStatusException(NOT_FOUND, "Restaurant not found");
        }
        store.event(id, null, PLACED, actor.user(), actor.role().name(), null);
        return store.load(id, false);
    }

    @Transactional
    public Order change(Actor actor, UUID id, Status next, String reason) {
        Order order = store.load(id, true);
        actor.checkAccess(order);
        validate(order, actor.role(), next);
        String column = next.name().toLowerCase(Locale.ROOT) + "_at";
        db.update("UPDATE orders SET status=?, " + column + "=clock_timestamp(), updated_at=clock_timestamp(), "
                + "cancellation_reason=? WHERE id=?", next.name(), next == CANCELLED ? reason : null, id);
        if (next.terminal() && order.assignedRiderId() != null) {
            db.update("UPDATE riders SET active_order_count=greatest(0,active_order_count-1) WHERE id=?",
                    order.assignedRiderId());
        }
        if (next == CANCELLED) {
            db.update("""
                    UPDATE dispatch_offers SET status='CANCELLED',responded_at=clock_timestamp()
                    WHERE order_id=? AND status='PENDING'
                    """, id);
        }
        store.event(id, order.status(), next, actor.user(), actor.role().name(), reason);
        Order updated = store.load(id, false);
        notifications.afterCommit(updated);
        return updated;
    }

    private void validate(Order order, Role role, Status next) {
        Status current = order.status();
        boolean allowed = role == Role.ADMIN || switch (next) {
            case ACCEPTED, READY -> role == Role.RESTAURANT;
            case PICKED_UP, DELIVERED -> role == Role.RIDER;
            case CANCELLED -> switch (role) {
                case CUSTOMER -> current == PLACED || current == ACCEPTED;
                case RESTAURANT -> current == PLACED || current == ACCEPTED || current == READY;
                default -> false;
            };
            default -> false;
        };
        if (!current.allows(next) || !allowed) {
            throw new Conflict("INVALID_STATUS_TRANSITION", "Cannot change " + current + " to " + next);
        }
        if (next == ACCEPTED && !"PAID".equals(order.paymentStatus())) {
            throw new Conflict("PAYMENT_REQUIRED", "Payment must be completed before acceptance");
        }
    }
}
