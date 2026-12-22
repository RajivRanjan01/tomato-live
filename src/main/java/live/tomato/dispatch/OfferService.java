package live.tomato.dispatch;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;
import java.util.*;
import live.tomato.common.Conflict;
import live.tomato.orders.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
class OfferService {
    record Summary(@JsonProperty("offer_id") UUID id, @JsonProperty("order_id") UUID order) {}
    private record Offer(UUID id, UUID order, UUID rider, String status, Instant expires) {}

    private final JdbcTemplate db;
    private final OrderStore orders;
    private final DispatchQueue queue;
    private final OrderNotifications notifications;

    OfferService(JdbcTemplate db, OrderStore orders, DispatchQueue queue, OrderNotifications notifications) {
        this.db = db;
        this.orders = orders;
        this.queue = queue;
        this.notifications = notifications;
    }

    List<Summary> active(UUID rider) {
        return db.query("""
                SELECT id,order_id FROM dispatch_offers
                WHERE rider_id=? AND status='PENDING' AND expires_at>clock_timestamp()
                ORDER BY expires_at
                """, (row, index) -> new Summary(row.getObject(1, UUID.class), row.getObject(2, UUID.class)), rider);
    }

    private Optional<Offer> lock(UUID id) {
        return db.query("SELECT * FROM dispatch_offers WHERE id=? FOR UPDATE", (row, index) ->
                new Offer(id, row.getObject("order_id", UUID.class), row.getObject("rider_id", UUID.class),
                        row.getString("status"), row.getTimestamp("expires_at").toInstant()), id).stream().findFirst();
    }

    private void finish(UUID id, String status) {
        db.update("UPDATE dispatch_offers SET status=?,responded_at=clock_timestamp() WHERE id=?", status, id);
    }

    private void expire(Offer offer) {
        finish(offer.id(), "EXPIRED");
        queue.expire(offer.id(), offer.order(), offer.rider());
    }

    @Transactional
    public void sweep(UUID id) {
        var found = lock(id);
        if (found.isEmpty() || !found.get().status().equals("PENDING")) {
            queue.remove(id);
        } else if (!found.get().expires().isAfter(Instant.now())) {
            expire(found.get());
        } else {
            queue.deadline(id, found.get().expires().toEpochMilli());
        }
    }

    @Transactional(noRollbackFor = Conflict.class)
    public Order accept(UUID rider, UUID id) {
        UUID orderId = db.query("SELECT order_id FROM dispatch_offers WHERE id=?",
                (row, index) -> row.getObject(1, UUID.class), id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Offer not found"));
        Order order = orders.load(orderId, true);
        boolean available = db.query("""
                SELECT active_order_count < capacity FROM riders WHERE id=? FOR UPDATE
                """, (row, index) -> row.getBoolean(1), rider).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Rider not found"));
        Offer offer = lock(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Offer not found"));
        if (!rider.equals(offer.rider()) || !orderId.equals(offer.order())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Offer belongs to another rider");
        }
        if ("EXPIRED".equals(offer.status())) {
            throw new Conflict("OFFER_EXPIRED", "Offer expired");
        }
        if (!"PENDING".equals(offer.status())) {
            throw new Conflict("OFFER_NOT_PENDING", "Offer already resolved");
        }
        if (!offer.expires().isAfter(Instant.now())) {
            expire(offer);
            throw new Conflict("OFFER_EXPIRED", "Offer expired");
        }
        if (order.assignedRiderId() != null || order.status() != Status.READY) {
            finish(id, "CANCELLED");
            queue.remove(id);
            throw new Conflict("ORDER_UNAVAILABLE", "Order is no longer available");
        }
        if (!available) {
            finish(id, "CANCELLED");
            queue.remove(id);
            DispatchQueue.afterCommit(() -> queue.enqueue(orderId));
            throw new Conflict("CAPACITY_EXCEEDED", "Rider has reached capacity");
        }
        finish(id, "ACCEPTED");
        db.update("UPDATE orders SET assigned_rider_id=?, updated_at=clock_timestamp() WHERE id=?", rider, orderId);
        db.update("UPDATE riders SET active_order_count=active_order_count+1 WHERE id=?", rider);
        Order assigned = orders.load(orderId, false);
        queue.remove(id);
        notifications.afterCommit(assigned);
        return assigned;
    }
}
