package live.tomato.dispatch;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import org.slf4j.*;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import static live.tomato.dispatch.DispatchQueue.*;

@Component
class DispatchWorker {
    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);
    private static final String GROUP = "dispatch-workers";
    private static final DefaultRedisScript<Long> INIT = new DefaultRedisScript<>("""
            local result = redis.pcall('XGROUP','CREATE',KEYS[1],ARGV[1],'0','MKSTREAM')
            if result.err and not string.find(result.err,'BUSYGROUP') then return result end
            return 1
            """, Long.class);
    private final Consumer consumer = Consumer.from(GROUP, UUID.randomUUID().toString());
    private final StringRedisTemplate redis;
    private final StreamOperations<String,String,String> streams;
    private final DispatchService service;
    private final OfferService offers;
    private final DispatchQueue queue;
    private volatile boolean initialized;

    DispatchWorker(StringRedisTemplate redis, DispatchService service, OfferService offers, DispatchQueue queue) {
        this.redis = redis;
        this.streams = redis.opsForStream();
        this.service = service;
        this.offers = offers;
        this.queue = queue;
    }

    @Scheduled(fixedDelay = 150)
    void consume() {
        if (!initialized) {
            redis.execute(INIT, List.of(STREAM), GROUP);
            initialized = true;
        }
        try {
            queue.promote();
            process(streams.read(consumer, StreamReadOptions.empty().count(8),
                    StreamOffset.create(STREAM, ReadOffset.lastConsumed())));
        } catch (RuntimeException error) {
            initialized = false;
            throw error;
        }
    }

    private void process(List<MapRecord<String,String,String>> records) {
        if (records.isEmpty()) {
            return;
        }
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            records.forEach(record -> tasks.execute(() -> dispatch(record)));
        }
    }

    private void dispatch(MapRecord<String,String,String> record) {
        try {
            service.dispatch(UUID.fromString(record.getValue().get("orderId")));
            streams.acknowledge(STREAM, GROUP, record.getId());
        } catch (RuntimeException error) {
            log.error("Dispatch failed for stream entry {}", record.getId(), error);
        }
    }

    @Scheduled(fixedDelay = 10000, initialDelay = 10000)
    void recover() {
        if (!initialized) {
            return;
        }
        Duration idle = Duration.ofSeconds(30);
        var ids = streams.pending(STREAM, GROUP, Range.unbounded(), 8).stream()
                .filter(p -> p.getElapsedTimeSinceLastDelivery().compareTo(idle) >= 0)
                .map(PendingMessage::getId).toArray(RecordId[]::new);
        if (ids.length > 0) {
            process(streams.claim(STREAM, GROUP, consumer.getName(), idle, ids));
        }
    }

    @Scheduled(fixedRate = 1000)
    void sweep() {
        for (String id : redis.opsForZSet().rangeByScore(DEADLINES, 0, System.currentTimeMillis(), 0, 200)) {
            offers.sweep(UUID.fromString(id));
        }
    }
}
