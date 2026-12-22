package live.tomato.locations;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import live.tomato.orders.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

@Service
public class RiderLocations {
    private static final DefaultRedisScript<Long> PING = new DefaultRedisScript<>("""
            redis.call('GEOADD',KEYS[1],ARGV[3],ARGV[5],ARGV[1])
            redis.call('ZADD',KEYS[2],ARGV[4],ARGV[1])
            redis.call('HSET',KEYS[3],'lat',ARGV[2],'lng',ARGV[3],'ts',ARGV[4])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> CLEAN = new DefaultRedisScript<>("""
            local stale = redis.call('ZRANGEBYSCORE',KEYS[2],'-inf','('..ARGV[1],'LIMIT',0,500)
            if #stale > 0 then
                redis.call('ZREM',KEYS[1],unpack(stale))
                redis.call('ZREM',KEYS[2],unpack(stale))
            end
            return #stale
            """, Long.class);
    private static final DefaultRedisScript<Long> ROUTE = new DefaultRedisScript<>("""
            local previous = redis.call('HGET',KEYS[2],'status')
            if ARGV[2]=='DELIVERED' or ARGV[2]=='CANCELLED' then
                redis.call('SREM',KEYS[1],ARGV[1])
                redis.call('DEL',KEYS[2])
                redis.call('HSET',KEYS[2],'status','closed')
                redis.call('EXPIRE',KEYS[2],3600)
            elseif previous~='closed' and previous~='PICKED_UP' then
                redis.call('HSET',KEYS[2],'status',ARGV[2],'py',ARGV[3],'px',ARGV[4],'dy',ARGV[5],'dx',ARGV[6])
                redis.call('SADD',KEYS[1],ARGV[1])
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final long offlineMillis;

    public RiderLocations(StringRedisTemplate redis, ObjectMapper json,
                          @Value("${RIDER_OFFLINE_SECONDS:60}") long offlineSeconds) {
        this.redis = redis;
        this.json = json;
        this.offlineMillis = offlineSeconds * 1000;
    }

    public long cutoff() {
        return System.currentTimeMillis() - offlineMillis;
    }

    @Scheduled(fixedRate = 5000)
    public void clean() {
        String cutoff = Long.toString(cutoff());
        long removed;
        do {
            removed = redis.execute(CLEAN, List.of("riders:geo", "riders:last_seen"), cutoff);
        } while (removed == 500);
    }

    public void updateRoute(Order order) {
        redis.execute(ROUTE, List.of("rider:active_orders:" + order.assignedRiderId(), "order:route:" + order.id()),
                order.id().toString(), order.status().name(), Double.toString(order.pickupLat()),
                Double.toString(order.pickupLng()), Double.toString(order.dropoffLat()), Double.toString(order.dropoffLng()));
    }

    public long ping(UUID rider, double lat, double lng) {
        long now = System.currentTimeMillis();
        double geoLat = Math.clamp(lat, -85.05112878, 85.05112878);
        redis.execute(PING, List.of("riders:geo", "riders:last_seen", "rider:loc:" + rider),
                rider.toString(), Double.toString(lat), Double.toString(lng), Long.toString(now), Double.toString(geoLat));
        for (String id : redis.opsForSet().members("rider:active_orders:" + rider)) {
            var route = redis.<String,String>opsForHash().entries("order:route:" + id);
            if (!route.containsKey("py")) {
                continue;
            }
            var pickup = new Eta.Point(Double.parseDouble(route.get("py")), Double.parseDouble(route.get("px")));
            var dropoff = new Eta.Point(Double.parseDouble(route.get("dy")), Double.parseDouble(route.get("dx")));
            long eta = Eta.assigned(Status.valueOf(route.get("status")), pickup, dropoff, new Eta.Point(lat, lng));
            var message = json.createObjectNode().put("type", "location").put("rider_id", rider.toString())
                    .put("lat", lat).put("lng", lng).put("ts", now).put("eta_seconds", eta);
            redis.convertAndSend("order:track:" + id, message.toString());
        }
        return now;
    }
}
