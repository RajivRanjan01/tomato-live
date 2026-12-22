package live.tomato.eval;

import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
class RiderSeed {
    private static final DefaultRedisScript<Long> SEED = new DefaultRedisScript<>("""
            for i=3,#KEYS do
                local j = (i-3)*3+2
                local id,lat,lng = ARGV[j],ARGV[j+1],ARGV[j+2]
                redis.call('GEOADD',KEYS[1],lng,lat,id)
                redis.call('ZADD',KEYS[2],ARGV[1],id)
                redis.call('HSET',KEYS[i],'lat',lat,'lng',lng,'ts',ARGV[1])
            end
            return #KEYS-2
            """, Long.class);

    private final StringRedisTemplate redis;

    RiderSeed(StringRedisTemplate redis) {
        this.redis = redis;
    }

    void publish(Map<UUID, EvalController.Near> locations, long ts) {
        if (locations.isEmpty()) {
            return;
        }
        var keys = new ArrayList<>(List.of("riders:geo", "riders:last_seen"));
        var args = new ArrayList<>(List.of(Long.toString(ts)));
        locations.forEach((id, point) -> {
            keys.add("rider:loc:" + id);
            args.addAll(List.of(id.toString(), point.lat().toString(), point.lng().toString()));
        });
        redis.execute(SEED, keys, args.toArray());
    }
}
