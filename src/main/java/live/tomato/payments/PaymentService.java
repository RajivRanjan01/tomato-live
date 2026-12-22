package live.tomato.payments;

import live.tomato.common.Conflict;
import live.tomato.orders.OrderStore;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

@Service
public class PaymentService {
    private final JdbcTemplate db;
    private final OrderStore orders;

    public PaymentService(JdbcTemplate db, OrderStore orders) {
        this.db = db;
        this.orders = orders;
    }

    @Transactional
    public void apply(WebhookController.Event event, String hash) {
        var data = event.data();
        int inserted = db.update("""
                INSERT INTO processed_webhooks(event_id,event_type,order_id,payload_hash,processed_at)
                VALUES (?,?,?,?,now()) ON CONFLICT (event_id) DO NOTHING
                """, event.id(), event.type(), data.orderId(), hash);
        if (inserted == 0) {
            throw new Conflict("WEBHOOK_REPLAY", "Webhook event already processed");
        }
        var order = orders.load(data.orderId(), true);
        if (data.amount() != null && order.total().compareTo(data.amount()) != 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Payment amount does not match order total");
        }
        db.update("UPDATE orders SET payment_status='PAID',updated_at=clock_timestamp() WHERE id=?", order.id());
        orders.event(order.id(), order.status(), order.status(), null, "SYSTEM", event.type());
    }
}
