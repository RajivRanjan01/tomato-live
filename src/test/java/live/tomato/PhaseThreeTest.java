package live.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {"eval.hooks.enabled=true", "dispatch.scheduling=true"})
@DirtiesContext
class PhaseThreeTest extends IntegrationTest {
    record Rider(UUID id, String token) {
        String path() {
            return "/api/riders/" + id;
        }
    }

    @Autowired JdbcTemplate db;
    @Autowired StringRedisTemplate redis;
    @Autowired TransactionTemplate transactions;

    private static final AtomicInteger REGION = new AtomicInteger(20);
    private final int lat = REGION.incrementAndGet();
    private Rider first;
    private Rider second;
    private UUID customer;
    private UUID restaurant;
    private String owner;

    @BeforeEach
    void setup() throws Exception {
        var actors = request("/api/eval/actors", """
                {"riders":2,"restaurants":1,"customers":1,"near":{"lat":%d,"lng":20},"rider_capacity":2}
                """.formatted(lat), 200);
        first = rider(actors.at("/riders/0"));
        second = rider(actors.at("/riders/1"));
        customer = UUID.fromString(actors.at("/customers/0/id").asText());
        restaurant = UUID.fromString(actors.at("/restaurants/0/id").asText());
        owner = actors.at("/restaurants/0/token").asText();
        ping(first, 20.001);
        ping(second, 20.01);
    }

    private Rider rider(JsonNode node) {
        return new Rider(UUID.fromString(node.get("id").asText()), node.get("token").asText());
    }

    private void ping(Rider rider, double lng) throws Exception {
        mvc.perform(post(rider.path() + "/location").header("Authorization", "Bearer " + rider.token())
                .contentType(APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("lat", lat, "lng", lng))))
                .andExpect(status().isOk());
    }

    private UUID acceptedOrder() {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO orders(id,customer_id,restaurant_id,idempotency_key,status,payment_status,total,
                                   pickup_lat,pickup_lng,dropoff_lat,dropoff_lng,placed_at,accepted_at,updated_at)
                VALUES (?,?,?,?,'ACCEPTED','PAID',10,?,20,?,20.02,now(),now(),now())
                """, id, customer, restaurant, id.toString(), lat, lat);
        return id;
    }

    private void change(UUID id, String status) throws Exception {
        mvc.perform(post("/api/orders/" + id + "/status").header("Authorization", "Bearer " + owner)
                .contentType(APPLICATION_JSON).content(json.writeValueAsBytes(Map.of("status", status))))
                .andExpect(status().isOk());
    }

    private UUID ready() throws Exception {
        UUID id = acceptedOrder();
        change(id, "READY");
        return id;
    }

    private UUID pending(UUID order, Rider rider) {
        return await().atMost(Duration.ofSeconds(12)).until(() -> db.query("""
                SELECT id FROM dispatch_offers WHERE order_id=? AND rider_id=? AND status='PENDING'
                """, (row, i) -> row.getObject(1, UUID.class), order, rider.id()).stream().findFirst().orElse(null),
                Objects::nonNull);
    }

    private JsonNode offers(Rider rider) throws Exception {
        var response = mvc.perform(get(rider.path() + "/offers").header("Authorization", "Bearer " + rider.token()))
                .andExpect(status().isOk()).andReturn();
        return json.readTree(response.getResponse().getContentAsByteArray());
    }

    private MvcResult accept(Rider rider, UUID offer) throws Exception {
        return mvc.perform(post(rider.path() + "/offers/" + offer + "/accept")
                .header("Authorization", "Bearer " + rider.token())).andReturn();
    }

    private <T> List<T> race(List<Callable<T>> calls) throws Exception {
        var start = new CyclicBarrier(calls.size());
        try (var pool = Executors.newFixedThreadPool(calls.size())) {
            var futures = calls.stream().map(call -> pool.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return call.call();
            })).toList();
            List<T> results = new ArrayList<>();
            for (var future : futures) {
                results.add(future.get(20, TimeUnit.SECONDS));
            }
            return results;
        }
    }

    private void checkLoad(Rider rider, int count) {
        assertThat(db.queryForObject("SELECT active_order_count FROM riders WHERE id=?", Integer.class, rider.id()))
                .isEqualTo(count);
        assertThat(redis.opsForSet().size("rider:active_orders:" + rider.id())).isEqualTo((long) count);
        assertThat(db.queryForObject("""
                SELECT count(*) FROM orders WHERE assigned_rider_id=? AND status IN ('READY','PICKED_UP')
                """, Integer.class, rider.id())).isEqualTo(count);
    }

    @Test
    void tenAcceptsExactlyOneWinner() throws Exception {
        UUID order = ready();
        UUID offer = pending(order, first);
        assertThat(offers(first)).isEqualTo(json.readTree("""
                {"offers":[{"offer_id":"%s","order_id":"%s"}]}
                """.formatted(offer, order)));
        List<Integer> responses = race(Collections.nCopies(10, () -> accept(first, offer).getResponse().getStatus()));
        assertThat(responses).containsOnly(200, 409).filteredOn(code -> code == 200).hasSize(1);
        assertThat(offers(first).get("offers").size()).isZero();
        checkLoad(first, 1);
        assertThat(redis.opsForZSet().score("dispatch:offer_deadlines", offer.toString())).isNull();
        ping(first, 20.005);
        change(order, "CANCELLED");
        checkLoad(first, 0);
    }

    @Test
    void parallelDispatchAndCapacityRaces() throws Exception {
        db.update("UPDATE riders SET capacity=1 WHERE id=?", first.id());
        List<UUID> orders = race(Collections.nCopies(6, this::ready));
        var remaining = new ArrayList<>(orders);
        for (Rider rider : List.of(first, second)) {
            List<Callable<Integer>> calls = new ArrayList<>();
            for (UUID order : remaining) {
                UUID offer = pending(order, rider);
                calls.add(() -> accept(rider, offer).getResponse().getStatus());
            }
            int capacity = rider == first ? 1 : 2;
            assertThat(race(calls)).containsOnly(200, 409).filteredOn(code -> code == 200).hasSize(capacity);
            checkLoad(rider, capacity);
            remaining.removeIf(id -> db.queryForObject("SELECT assigned_rider_id IS NOT NULL FROM orders WHERE id=?",
                    Boolean.class, id));
        }
        assertThat(remaining).hasSize(3);
        for (UUID id : orders) {
            assertThat(db.queryForObject("SELECT count(*) FROM dispatch_offers WHERE order_id=? AND status='ACCEPTED'",
                    Integer.class, id)).isEqualTo(remaining.contains(id) ? 0 : 1);
            change(id, "CANCELLED");
        }
        checkLoad(first, 0);
        checkLoad(second, 0);
    }

    @Test
    void lateAcceptCommitsExpirationAndRedispatches() throws Exception {
        UUID order = ready();
        UUID offer = pending(order, first);
        expire(offer);
        assertThat(offers(first).get("offers").size()).isZero();
        var response = accept(first, offer).getResponse();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(json.readTree(response.getContentAsByteArray()).get("code").asText()).isEqualTo("OFFER_EXPIRED");
        checkExpired(order, offer);
    }

    @Test
    void scheduledSweepRedispatches() throws Exception {
        UUID order = ready();
        UUID offer = pending(order, first);
        await().until(() -> redis.opsForZSet().score("dispatch:offer_deadlines", offer.toString()) != null);
        expire(offer);
        redis.opsForZSet().add("dispatch:offer_deadlines", offer.toString(), System.currentTimeMillis() - 1);
        checkExpired(order, offer);
    }

    private void expire(UUID offer) {
        db.update("UPDATE dispatch_offers SET expires_at=clock_timestamp()-interval '1 second' WHERE id=?", offer);
    }

    private void checkExpired(UUID order, UUID offer) {
        pending(order, second);
        assertThat(db.queryForObject("SELECT status FROM dispatch_offers WHERE id=?", String.class, offer))
                .isEqualTo("EXPIRED");
        assertThat(redis.opsForSet().isMember("dispatch:excluded:" + order, first.id().toString())).isTrue();
        checkLoad(first, 0);
    }

    @Test
    void offlineRidersAreExcludedAndRetryFindsReturningRider() throws Exception {
        var before = db.queryForMap("SELECT last_lat,last_lng,last_seen_at FROM riders WHERE id=?", first.id());
        for (Rider rider : List.of(first, second)) {
            redis.opsForZSet().add("riders:last_seen", rider.id().toString(), System.currentTimeMillis() - 61000);
        }
        UUID order = ready();
        await().until(() -> redis.opsForZSet().score("dispatch:retries", order.toString()) != null);
        assertThat(offers(first).get("offers").size()).isZero();
        ping(first, 20.003);
        pending(order, first);
        await().atMost(Duration.ofSeconds(8)).until(() ->
                redis.opsForZSet().score("riders:last_seen", second.id().toString()) == null);
        assertThat(redis.opsForZSet().score("riders:geo", second.id().toString())).isNull();
        assertThat(redis.opsForZSet().score("riders:geo", first.id().toString())).isNotNull();
        assertThat(db.queryForMap("SELECT last_lat,last_lng,last_seen_at FROM riders WHERE id=?", first.id()))
                .isEqualTo(before);
    }

    @Test
    void compatibleBatchWinsOverCloserFreeRider() throws Exception {
        UUID original = ready();
        assertThat(accept(first, pending(original, first)).getResponse().getStatus()).isEqualTo(200);
        ping(second, 20);
        UUID next = ready();
        UUID offer = pending(next, first);
        assertThat(db.queryForObject("SELECT batched FROM dispatch_offers WHERE id=?", Boolean.class, offer)).isTrue();
    }

    @Test
    void surgeReachesBeyondFiveKilometres() throws Exception {
        ping(first, 20.07);
        ping(second, 20.12);
        long online = redis.opsForZSet().size("riders:last_seen");
        db.update("""
                INSERT INTO orders(id,customer_id,restaurant_id,idempotency_key,status,payment_status,total,
                                   pickup_lat,pickup_lng,dropoff_lat,dropoff_lng,placed_at,accepted_at,ready_at,updated_at)
                SELECT gen_random_uuid(),?,?,gen_random_uuid()::text,'READY','PAID',10,?,20,?,20.02,
                       now(),now(),now(),now() FROM generate_series(1,?)
                """, customer, restaurant, lat, lat, online * 2);
        try {
            UUID order = ready();
            UUID offer = pending(order, first);
            assertThat(db.queryForObject("SELECT distance_km FROM dispatch_offers WHERE id=?", Double.class, offer))
                    .isGreaterThan(5);
            assertThat(db.queryForObject("SELECT surge_multiplier FROM orders WHERE id=?", Double.class, order))
                    .isGreaterThan(1);
            change(order, "CANCELLED");
        } finally {
            db.update("UPDATE orders SET status='CANCELLED' WHERE customer_id=? AND status='READY'", customer);
        }
    }

    @Test
    void riderScopeAndCoordinateValidation() throws Exception {
        mvc.perform(get(first.path() + "/offers").header("Authorization", "Bearer " + second.token()))
                .andExpect(status().isForbidden());
        mvc.perform(post(first.path() + "/location").header("Authorization", "Bearer " + owner)
                .contentType(APPLICATION_JSON).content("{\"lat\":0,\"lng\":0}"))
                .andExpect(status().isForbidden());
        mvc.perform(post(first.path() + "/location").header("Authorization", "Bearer " + first.token())
                .contentType(APPLICATION_JSON).content("{\"lat\":91,\"lng\":0}"))
                .andExpect(status().isBadRequest());
        UUID order = ready();
        UUID offer = pending(order, first);
        assertThat(accept(second, offer).getResponse().getStatus()).isEqualTo(403);
        assertThat(pending(order, first)).isEqualTo(offer);
    }

    @Test
    void rolledBackReadyNeverPublishes() {
        UUID id = acceptedOrder();
        transactions.executeWithoutResult(tx -> {
            try {
                change(id, "READY");
            } catch (Exception error) {
                throw new AssertionError(error);
            }
            tx.setRollbackOnly();
        });
        assertThat(redis.opsForStream().range("dispatch:stream", Range.unbounded()))
                .noneMatch(entry -> id.toString().equals(entry.getValue().get("orderId")));
        assertThat(db.queryForObject("SELECT status FROM orders WHERE id=?", String.class, id)).isEqualTo("ACCEPTED");
    }
}
