package live.tomato.dispatch;

import java.time.Duration;
import java.util.*;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;

@Component
public class DispatchQueue {
    static final String STREAM = "dispatch:stream";
    static final String DEADLINES = "dispatch:offer_deadlines";
    static final String RETRIES = "dispatch:retries";
    private static final DefaultRedisScript<Long> RETRY = new DefaultRedisScript<>("""
            local due = redis.call('ZRANGEBYSCORE',KEYS[1],'-inf',ARGV[1],'LIMIT',0,100)
            for _,id in ipairs(due) do
                local attempt = redis.call('HINCRBY',KEYS[3],id,1)
                redis.call('XADD',KEYS[2],'*','orderId',id,'enqueuedAt',ARGV[1],'attempt',attempt)
                redis.call('ZREM',KEYS[1],id)
            end
            return #due
            """, Long.class);
    private final StringRedisTemplate redis;

    public DispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }

    public void enqueue(UUID order) {
        redis.opsForStream().add(STREAM, Map.of("orderId", order.toString(),
                "enqueuedAt", Long.toString(System.currentTimeMillis()), "attempt", "0"));
    }

    void retry(UUID order) {
        afterCommit(() -> redis.opsForZSet().add(RETRIES, order.toString(), System.currentTimeMillis() + 2000));
    }

    void promote() {
        redis.execute(RETRY, List.of(RETRIES, STREAM, "dispatch:attempts"), Long.toString(System.currentTimeMillis()));
    }

    void clearRetry(UUID order) {
        redis.opsForZSet().remove(RETRIES, order.toString());
        redis.opsForHash().delete("dispatch:attempts", order.toString());
    }

    void deadline(UUID offer, long expires) {
        afterCommit(() -> redis.opsForZSet().add(DEADLINES, offer.toString(), expires));
    }

    void remove(UUID offer) {
        afterCommit(() -> redis.opsForZSet().remove(DEADLINES, offer.toString()));
    }

    void expire(UUID offer, UUID order, UUID rider) {
        afterCommit(() -> {
            String key = "dispatch:excluded:" + order;
            redis.opsForSet().add(key, rider.toString());
            redis.expire(key, Duration.ofMinutes(30));
            enqueue(order);
            redis.opsForZSet().remove(DEADLINES, offer.toString());
        });
    }
}
