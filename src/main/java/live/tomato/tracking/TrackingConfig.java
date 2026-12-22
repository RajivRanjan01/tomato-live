package live.tomato.tracking;

import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration
class TrackingConfig {
    @Bean
    RedisMessageListenerContainer trackingListeners(RedisConnectionFactory factory) {
        var listeners = new RedisMessageListenerContainer();
        listeners.setConnectionFactory(factory);
        return listeners;
    }

    @Bean
    Heartbeats heartbeats() {
        return new Heartbeats();
    }

    static final class Heartbeats implements AutoCloseable {
        private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(2,
                Thread.ofPlatform().name("tracking-ping-", 0).factory());

        Heartbeats() {
            timer.setRemoveOnCancelPolicy(true);
        }

        ScheduledFuture<?> schedule(Runnable ping) {
            return timer.scheduleAtFixedRate(ping, 15, 15, TimeUnit.SECONDS);
        }

        @Override
        public void close() {
            timer.shutdownNow();
        }
    }
}
