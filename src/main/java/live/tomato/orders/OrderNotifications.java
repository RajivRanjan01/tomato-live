package live.tomato.orders;

import com.fasterxml.jackson.databind.ObjectMapper;
import live.tomato.dispatch.DispatchQueue;
import live.tomato.locations.RiderLocations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

@Component
public class OrderNotifications {
    private final RiderLocations locations;
    private final DispatchQueue queue;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    OrderNotifications(StringRedisTemplate redis, ObjectMapper json, RiderLocations locations, DispatchQueue queue) {
        this.locations = locations;
        this.queue = queue;
        this.redis = redis;
        this.json = json;
    }

    public void afterCommit(Order order) {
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
        if (order.status() == Status.READY && order.assignedRiderId() == null) {
            queue.enqueue(order.id());
        }
        if (order.assignedRiderId() != null) {
            locations.updateRoute(order);
        }
        var message = json.createObjectNode().put("status", order.status().name())
                .put("eta_seconds", order.etaSeconds()).put("ts", ts);
        message.set("rider_id", json.valueToTree(order.assignedRiderId()));
        redis.convertAndSend("order:track:" + id, message.toString());
    }
}
