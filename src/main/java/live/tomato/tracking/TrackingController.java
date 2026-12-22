package live.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import live.tomato.orders.*;
import org.springframework.data.redis.connection.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.*;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
class TrackingController {
    private final RedisMessageListenerContainer listeners;
    private final TrackingConfig.Heartbeats heartbeats;
    private final OrderStore orders;
    private final StringRedisTemplate redis;
    private final ObjectMapper json;

    TrackingController(RedisMessageListenerContainer listeners, TrackingConfig.Heartbeats heartbeats,
                       OrderStore orders, StringRedisTemplate redis, ObjectMapper json) {
        this.listeners = listeners;
        this.heartbeats = heartbeats;
        this.orders = orders;
        this.redis = redis;
        this.json = json;
    }

    @GetMapping(value = "/api/orders/{id}/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    SseEmitter track(@PathVariable UUID id, @AuthenticationPrincipal Jwt jwt) throws IOException {
        Actor actor = Actor.from(jwt);
        actor.checkAccess(orders.load(id, false));
        return new Subscription(id).open(actor);
    }

    private final class Subscription implements MessageListener {
        private final UUID id;
        private final ChannelTopic topic;
        private final SseEmitter emitter = new SseEmitter(0L);
        private ScheduledFuture<?> heartbeat;
        private boolean closed;

        Subscription(UUID id) {
            this.id = id;
            topic = new ChannelTopic("order:track:" + id);
            emitter.onCompletion(this::close);
            emitter.onTimeout(this::close);
            emitter.onError(error -> close());
        }

        synchronized SseEmitter open(Actor actor) throws IOException {
            try {
                listeners.addMessageListener(this, topic);
                Order order = orders.load(id, false);
                actor.checkAccess(order);
                var snapshot = json.createObjectNode().put("order_id", id.toString())
                        .put("status", order.status().name()).put("payment_status", order.paymentStatus())
                        .put("eta_seconds", order.etaSeconds()).put("ts", System.currentTimeMillis());
                snapshot.set("rider_id", json.valueToTree(order.assignedRiderId()));
                Map<String,String> location = order.assignedRiderId() == null ? Map.of()
                        : redis.<String,String>opsForHash().entries("rider:loc:" + order.assignedRiderId());
                for (String field : List.of("lat", "lng")) {
                    snapshot.put(field, location.containsKey(field) ? Double.valueOf(location.get(field)) : null);
                }
                emitter.send(SseEmitter.event().name("snapshot").data(snapshot, MediaType.APPLICATION_JSON));
                if (order.status().terminal()) {
                    finish();
                } else {
                    heartbeat = heartbeats.schedule(this::ping);
                }
                return emitter;
            } catch (RuntimeException | IOException error) {
                close();
                throw error;
            }
        }

        @Override
        public synchronized void onMessage(Message message, byte[] pattern) {
            if (closed) {
                return;
            }
            try {
                var data = json.readValue(message.getBody(), ObjectNode.class);
                data.put("order_id", id.toString());
                String name = "location".equals(data.path("type").asText()) ? "location" : "status";
                emitter.send(SseEmitter.event().name(name).data(data, MediaType.APPLICATION_JSON));
                String status = data.path("status").asText();
                if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
                    finish();
                }
            } catch (IOException | IllegalStateException error) {
                close();
            }
        }

        private synchronized void ping() {
            if (!closed) {
                try {
                    emitter.send(SseEmitter.event().comment(" ping"));
                } catch (IOException | IllegalStateException error) {
                    close();
                }
            }
        }

        private void finish() {
            close();
            emitter.complete();
        }

        private synchronized void close() {
            if (!closed) {
                closed = true;
                if (heartbeat != null) {
                    heartbeat.cancel(false);
                }
                listeners.removeMessageListener(this, topic);
            }
        }
    }
}
