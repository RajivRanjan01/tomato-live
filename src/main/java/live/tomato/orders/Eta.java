package live.tomato.orders;

import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import static java.lang.Math.*;

@Component
class Eta {
    record Point(double lat, double lng) {
        double secondsTo(Point other) {
            double a = pow(sin(toRadians(other.lat - lat) / 2), 2)
                    + cos(toRadians(lat)) * cos(toRadians(other.lat))
                    * pow(sin(toRadians(other.lng - lng) / 2), 2);
            double km = 2 * 6371 * asin(min(1, sqrt(a)));
            return km * 1.3 / 25 * 3600;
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
        if (status == Status.PICKED_UP) {
            return round(rider.secondsTo(dropoff));
        }
        return round(pickup.secondsTo(dropoff) + (riderId == null ? 300 : rider.secondsTo(pickup) + 180));
    }
}
