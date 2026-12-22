package live.tomato.dispatch;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.*;
import live.tomato.locations.RiderLocations;
import live.tomato.orders.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class DispatchService {
    private static final DefaultRedisScript<List> SEARCH = new DefaultRedisScript<>("""
            local hits = redis.call('GEOSEARCH',KEYS[1],'FROMLONLAT',ARGV[1],ARGV[2],
                                    'BYRADIUS',ARGV[3],'km','ASC','WITHDIST')
            local result = {}
            for _,hit in ipairs(hits) do
                local seen = redis.call('ZSCORE',KEYS[2],hit[1])
                if seen and tonumber(seen)>=tonumber(ARGV[4]) and redis.call('SISMEMBER',KEYS[3],hit[1])==0 then
                    table.insert(result,hit[1])
                    table.insert(result,hit[2])
                end
            end
            return result
            """, List.class);

    private record Candidate(UUID id, double distance, boolean batched, boolean free) {}

    private final JdbcTemplate db;
    private final OrderStore orders;
    private final StringRedisTemplate redis;
    private final RiderLocations locations;
    private final DispatchQueue queue;
    private final double initialRadius;
    private final double maxRadius;
    private final long timeout;

    DispatchService(JdbcTemplate db, OrderStore orders, StringRedisTemplate redis, RiderLocations locations,
                    DispatchQueue queue, @Value("${DISPATCH_INITIAL_RADIUS_KM:5}") double initialRadius,
                    @Value("${DISPATCH_MAX_RADIUS_KM:15}") double maxRadius,
                    @Value("${DISPATCH_OFFER_TIMEOUT_SECONDS:30}") long timeout) {
        this.db = db;
        this.orders = orders;
        this.redis = redis;
        this.locations = locations;
        this.queue = queue;
        this.initialRadius = initialRadius;
        this.maxRadius = maxRadius;
        this.timeout = timeout;
    }

    @Transactional
    public void dispatch(UUID id) {
        Order order = orders.load(id, true);
        if (order.status() != Status.READY || order.assignedRiderId() != null || db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM dispatch_offers WHERE order_id=? AND status='PENDING')
                """, Boolean.class, id)) {
            DispatchQueue.afterCommit(() -> queue.clearRetry(id));
            return;
        }
        long cutoff = locations.cutoff();
        long online = redis.opsForZSet().count("riders:last_seen", cutoff, Double.POSITIVE_INFINITY);
        long demand = db.queryForObject("""
                SELECT count(*) FROM orders WHERE status='READY' AND assigned_rider_id IS NULL
                """, Long.class);
        double factor = Math.max(1, (double) demand / Math.max(1, online));
        double radius = Math.min(maxRadius, initialRadius * factor);
        db.update("UPDATE orders SET surge_multiplier=? WHERE id=?", Math.min(99.99, factor), id);
        var candidate = choose(order, radius, cutoff);
        if (candidate.isEmpty()) {
            queue.retry(id);
            return;
        }
        Candidate rider = candidate.get();
        UUID offer = UUID.randomUUID();
        Instant expires = Instant.now().plusSeconds(timeout);
        db.update("""
                INSERT INTO dispatch_offers(id,order_id,rider_id,status,distance_km,batched,created_at,expires_at)
                VALUES (?,?,?,'PENDING',?,?,clock_timestamp(),?)
                """, offer, id, rider.id(), rider.distance(), rider.batched(), Timestamp.from(expires));
        queue.deadline(offer, expires.toEpochMilli());
        DispatchQueue.afterCommit(() -> queue.clearRetry(id));
    }

    private Optional<Candidate> choose(Order order, double radius, long cutoff) {
        List<?> hits = redis.execute(SEARCH, List.of("riders:geo", "riders:last_seen", "dispatch:excluded:" + order.id()),
                Double.toString(order.pickupLng()), Double.toString(Math.clamp(order.pickupLat(), -85.05112878, 85.05112878)),
                Double.toString(radius), Long.toString(cutoff));
        if (hits.isEmpty()) {
            return Optional.empty();
        }
        var distances = new HashMap<UUID, Double>();
        for (int i = 0; i < hits.size(); i += 2) {
            distances.put(UUID.fromString(hits.get(i).toString()), Double.parseDouble(hits.get(i + 1).toString()));
        }
        var pickup = new Eta.Point(order.pickupLat(), order.pickupLng());
        var dropoff = new Eta.Point(order.dropoffLat(), order.dropoffLng());
        var candidates = new NamedParameterJdbcTemplate(db).query("""
                SELECT r.id,r.active_order_count,o.id AS active,o.pickup_lat,o.pickup_lng,o.dropoff_lat,o.dropoff_lng
                FROM riders r LEFT JOIN orders o ON o.assigned_rider_id=r.id AND o.status IN ('READY','PICKED_UP')
                WHERE r.id IN (:ids) AND r.online AND r.active_order_count < r.capacity
                """, Map.of("ids", distances.keySet()), (row, index) -> {
            UUID id = row.getObject("id", UUID.class);
            int count = row.getInt("active_order_count");
            boolean batch = count == 1 && row.getObject("active") != null
                    && pickup.kmTo(new Eta.Point(row.getDouble("pickup_lat"), row.getDouble("pickup_lng"))) <= 0.5
                    && dropoff.kmTo(new Eta.Point(row.getDouble("dropoff_lat"), row.getDouble("dropoff_lng"))) <= 2;
            return new Candidate(id, distances.get(id), batch, count == 0);
        });
        return candidates.stream().filter(c -> c.batched() || c.free())
                .min(Comparator.comparing(Candidate::batched).reversed().thenComparingDouble(Candidate::distance));
    }
}
