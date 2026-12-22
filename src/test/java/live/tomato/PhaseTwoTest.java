package live.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"eval.hooks.enabled=true", "WEBHOOK_SECRET=integration-secret", "dispatch.scheduling=false"})
class PhaseTwoTest extends IntegrationTest {
    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;

    private String customer;
    private String stranger;
    private String restaurant;
    private String rider;
    private UUID riderId;
    private String body;
    private final String key = UUID.randomUUID().toString();

    @BeforeEach
    void actors() throws Exception {
        var actors = request("/api/eval/actors", PhaseOneTest.BODY, 200);
        customer = actors.at("/customers/0/token").asText();
        stranger = actors.at("/customers/1/token").asText();
        restaurant = actors.at("/restaurants/0/token").asText();
        rider = actors.at("/riders/0/token").asText();
        riderId = UUID.fromString(actors.at("/riders/0/id").asText());
        body = """
                {"restaurant_id":"%s","items":[{"price":6.25,"quantity":2}]}
                """.formatted(actors.at("/restaurants/0/id").asText());
    }

    private JsonNode send(MockHttpServletRequestBuilder req, int expected) throws Exception {
        var response = mvc.perform(req.contentType(APPLICATION_JSON)).andExpect(status().is(expected))
                .andReturn().getResponse();
        var node = json.readTree(response.getContentAsByteArray());
        if (expected >= 400) {
            checkError(node);
        }
        return node;
    }

    private MockHttpServletRequestBuilder placement(String token) {
        return post("/api/orders").header("Authorization", "Bearer " + token).content(body);
    }

    private JsonNode place() throws Exception {
        return send(placement(customer).header("Idempotency-Key", key), 200);
    }

    private JsonNode read(String id, String token, int expected) throws Exception {
        return send(get("/api/orders/" + id).header("Authorization", "Bearer " + token), expected);
    }

    private JsonNode change(String id, String token, String status, int expected) throws Exception {
        return send(post("/api/orders/" + id + "/status").header("Authorization", "Bearer " + token)
                .content(json.writeValueAsBytes(Map.of("status", status, "reason", "test"))), expected);
    }

    private String event(String id, String amount) {
        return """
                { "id": "%s", "type":"payment.succeeded",
                  "data": {"order_id":"%s", "amount":%s} }
                """.formatted(key, id, amount);
    }

    private String signature(String raw, long offset) throws Exception {
        long t = Instant.now().getEpochSecond() + offset;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec("integration-secret".getBytes(UTF_8), "HmacSHA256"));
        return "t=" + t + ",v1=" + HexFormat.of().formatHex(mac.doFinal((t + "." + raw).getBytes(UTF_8)));
    }

    private JsonNode webhook(String raw, String signature, int expected) throws Exception {
        return send(post("/api/payments/webhook").header("X-Signature", signature).content(raw.getBytes(UTF_8)), expected);
    }

    private void pay(String id) throws Exception {
        String raw = event(id, "12.500");
        webhook(raw, signature(raw, 0), 200);
    }

    private int events(String id) {
        return db.queryForObject("SELECT count(*) FROM order_status_events WHERE order_id=?", Integer.class,
                UUID.fromString(id));
    }

    @Test
    void concurrentAndSequentialRetries() throws Exception {
        var barrier = new CyclicBarrier(8);
        var futures = new ArrayList<Future<JsonNode>>();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 8; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(10, TimeUnit.SECONDS);
                    return place();
                }));
            }
            var original = futures.getFirst().get(20, TimeUnit.SECONDS);
            for (var future : futures) {
                assertThat(future.get(20, TimeUnit.SECONDS)).isEqualTo(original);
            }
            assertThat(place()).isEqualTo(original);
            assertThat(original.path("total").asDouble()).isEqualTo(12.5);
            assertThat(original.path("status").asText()).isEqualTo("PLACED");
            assertThat(original.path("eta_seconds").asInt()).isBetween(403, 405);
            assertThat(events(original.get("id").asText())).isOne();
            assertThat(send(placement(stranger).header("Idempotency-Key", key), 200).get("id"))
                    .isNotEqualTo(original.get("id"));
        }
    }

    @Test
    void keysAccessAndInvalidTransitions() throws Exception {
        send(placement(customer), 400);
        send(placement(customer).header("Idempotency-Key", " "), 400);
        send(placement(restaurant).header("Idempotency-Key", key), 403);
        String id = place().get("id").asText();
        read(id, restaurant, 200);
        read(id, stranger, 403);
        read(id, rider, 403);
        change(id, stranger, "CANCELLED", 403);
        assertThat(change(id, restaurant, "READY", 409).path("code").asText()).isEqualTo("INVALID_STATUS_TRANSITION");
        assertThat(change(id, restaurant, "ACCEPTED", 409).path("code").asText()).isEqualTo("PAYMENT_REQUIRED");
        assertThat(events(id)).isOne();
        assertThat(change(id, customer, "CANCELLED", 200).get("eta_seconds").asInt()).isZero();
        change(id, restaurant, "ACCEPTED", 409);
        assertThat(events(id)).isEqualTo(2);
    }

    @Test
    void authenticatedRawBodyAndReplay() throws Exception {
        String id = place().get("id").asText();
        String raw = event(id, "12.5");
        webhook(raw, signature(raw + " ", 0), 401);
        webhook(raw, signature(raw, -310), 401);
        webhook(raw, signature(raw, 310), 401);
        webhook("{", "invalid", 401);
        String mismatch = event(id, "12.51");
        webhook(mismatch, signature(mismatch, 0), 400);
        String missing = event(UUID.randomUUID().toString(), "12.50");
        webhook(missing, signature(missing, 0), 404);
        assertThat(read(id, customer, 200).get("payment_status").asText()).isEqualTo("PENDING");
        assertThat(events(id)).isOne();
        pay(id);
        assertThat(read(id, customer, 200).get("payment_status").asText()).isEqualTo("PAID");
        assertThat(webhook(raw, signature(raw, 0), 409).get("code").asText()).isEqualTo("WEBHOOK_REPLAY");
        assertThat(events(id)).isEqualTo(2);
    }

    private String ready() throws Exception {
        String id = place().get("id").asText();
        pay(id);
        change(id, restaurant, "ACCEPTED", 200);
        change(id, restaurant, "READY", 200);
        assertThat(redis.opsForStream().range("dispatch:stream", Range.unbounded()))
                .anyMatch(record -> id.equals(record.getValue().get("orderId")));
        change(id, customer, "CANCELLED", 409);
        return id;
    }

    @Test
    void deliveryReleasesRider() throws Exception {
        String id = ready();
        db.update("UPDATE orders SET assigned_rider_id=? WHERE id=?", riderId, UUID.fromString(id));
        db.update("UPDATE riders SET active_order_count=1 WHERE id=?", riderId);
        redis.opsForSet().add("rider:active_orders:" + riderId, id);
        read(id, rider, 200);
        change(id, rider, "PICKED_UP", 200);
        change(id, restaurant, "CANCELLED", 409);
        assertThat(change(id, rider, "DELIVERED", 200).get("eta_seconds").asInt()).isZero();
        change(id, rider, "DELIVERED", 409);
        assertThat(events(id)).isEqualTo(6);
        assertThat(db.queryForObject("SELECT active_order_count FROM riders WHERE id=?", Integer.class, riderId)).isZero();
        assertThat(redis.opsForSet().isMember("rider:active_orders:" + riderId, id)).isFalse();
    }

    @Test
    void restaurantCancellationClosesPendingOffer() throws Exception {
        String id = ready();
        UUID offer = UUID.randomUUID();
        db.update("""
                INSERT INTO dispatch_offers(id,order_id,rider_id,status,created_at,expires_at)
                VALUES (?,?,?,'PENDING',now(),now()+interval '30 seconds')
                """, offer, UUID.fromString(id), riderId);
        change(id, restaurant, "CANCELLED", 200);
        assertThat(db.queryForObject("SELECT status FROM dispatch_offers WHERE id=?", String.class, offer))
                .isEqualTo("CANCELLED");
    }
}
