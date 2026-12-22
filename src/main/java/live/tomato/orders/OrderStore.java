package live.tomato.orders;

import java.sql.*;
import java.time.Instant;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.web.server.ResponseStatusException;

@Repository
public class OrderStore {
    private final JdbcTemplate db;
    private final Eta eta;

    public OrderStore(JdbcTemplate db, Eta eta) {
        this.db = db;
        this.eta = eta;
    }

    public Order load(UUID id, boolean lock) {
        String query = "SELECT * FROM orders WHERE id=?" + (lock ? " FOR UPDATE" : "");
        return db.query(query, this::map, id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Order not found"));
    }

    Optional<Order> original(UUID customer, String key) {
        return db.query("SELECT * FROM orders WHERE customer_id=? AND idempotency_key=?",
                this::map, customer, key).stream().findFirst();
    }

    public void event(UUID id, Status from, Status to, UUID user, String role, String note) {
        db.update("""
                INSERT INTO order_status_events(id,order_id,from_status,to_status,actor_user_id,actor_role,note,created_at)
                VALUES (?,?,?,?,?,?,?,clock_timestamp())
                """, UUID.randomUUID(), id, from == null ? null : from.name(), to.name(), user, role, note);
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        Timestamp value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Order map(ResultSet row, int index) throws SQLException {
        var pickup = new Eta.Point(row.getDouble("pickup_lat"), row.getDouble("pickup_lng"));
        var dropoff = new Eta.Point(row.getDouble("dropoff_lat"), row.getDouble("dropoff_lng"));
        UUID rider = row.getObject("assigned_rider_id", UUID.class);
        Status status = Status.valueOf(row.getString("status"));
        return new Order(row.getObject("id", UUID.class), row.getObject("customer_id", UUID.class),
                row.getObject("restaurant_id", UUID.class), rider, status, row.getString("payment_status"),
                row.getBigDecimal("total"), row.getBigDecimal("surge_multiplier"),
                pickup.lat(), pickup.lng(), dropoff.lat(), dropoff.lng(),
                time(row, "placed_at"), time(row, "accepted_at"), time(row, "ready_at"),
                time(row, "picked_up_at"), time(row, "delivered_at"), time(row, "cancelled_at"),
                time(row, "updated_at"), row.getString("cancellation_reason"),
                eta.seconds(status, pickup, dropoff, rider));
    }
}
