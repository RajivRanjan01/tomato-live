package live.tomato.orders;

import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import static java.lang.Math.*;

@Component
public class Eta {
    public record Point(double lat, double lng) {
        public double kmTo(Point other) {
            double a = pow(sin(toRadians(other.lat - lat) / 2), 2)
                    + cos(toRadians(lat)) * cos(toRadians(other.lat))
                    * pow(sin(toRadians(other.lng - lng) / 2), 2);
            return 2 * 6371 * asin(min(1, sqrt(a)));
        }

        double secondsTo(Point other) {
            return kmTo(other) * 1.3 / 25 * 3600;
        }
    }

    private final StringRedisTemplate redis;

    Eta(StringRedisTemplate redis) {
        this.redis = redis;
    }

    long seconds(Status status, Point pickup, Point dropoff, UUID riderId) {
        if (status.terminal()) {
            return 0;
        }
        Point rider = pickup;
        if (riderId != null) {
            var location = redis.<String, String>opsForHash().entries("rider:loc:" + riderId);
            if (location.containsKey("lat") && location.containsKey("lng")) {
                rider = new Point(Double.parseDouble(location.get("lat")), Double.parseDouble(location.get("lng")));
            }
        }
        return riderId == null && status != Status.PICKED_UP ? round(pickup.secondsTo(dropoff) + 300)
                : assigned(status, pickup, dropoff, rider);
    }

    public static long assigned(Status status, Point pickup, Point dropoff, Point rider) {
        if (status == Status.PICKED_UP) {
            return round(rider.secondsTo(dropoff));
        }
        return round(pickup.secondsTo(dropoff) + rider.secondsTo(pickup) + 180);
    }
}
