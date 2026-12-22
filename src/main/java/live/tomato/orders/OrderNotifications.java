package live.tomato.orders;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

@Component
class OrderNotifications {
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    OrderNotifications(StringRedisTemplate redis, ObjectMapper json) {
        this.redis = redis;
        this.json = json;
    }

    void afterCommit(Order order) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publish(order);
            }
        });
    }

    private void publish(Order order) {
        String id = order.id().toString();
        long ts = System.currentTimeMillis();
        if (order.status() == Status.READY) {
            redis.opsForStream().add("dispatch:stream", Map.of("orderId", id,
                    "enqueuedAt", Long.toString(ts), "attempt", "0"));
        }
        if (order.status().terminal() && order.assignedRiderId() != null) {
            redis.opsForSet().remove("rider:active_orders:" + order.assignedRiderId(), id);
        }
        var message = json.createObjectNode().put("status", order.status().name())
                .put("eta_seconds", order.etaSeconds()).put("ts", ts);
        message.set("rider_id", json.valueToTree(order.assignedRiderId()));
        redis.convertAndSend("order:track:" + id, message.toString());
    }
}
