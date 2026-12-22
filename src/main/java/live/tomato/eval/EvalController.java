package live.tomato.eval;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.IntStream;
import live.tomato.auth.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@ConditionalOnProperty(name = "eval.hooks.enabled", havingValue = "true")
public class EvalController {
    record Near(@NotNull @DecimalMin("-85.05") @DecimalMax("85.05") Double lat,
                @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
        Near offset() {
            var random = ThreadLocalRandom.current();
            double angle = random.nextDouble(2 * Math.PI);
            double degrees = random.nextDouble(0.5, 1.5) / 111.2;
            double y = lat + degrees * Math.cos(angle);
            double x = lng + degrees * Math.sin(angle) / Math.cos(Math.toRadians(lat));
            return new Near(Math.abs(y) > 85.05112878 ? 2 * lat - y : y, (x + 540) % 360 - 180);
        }
    }

    record Request(@NotNull @PositiveOrZero Integer riders, @NotNull @PositiveOrZero Integer restaurants,
                   @NotNull @PositiveOrZero Integer customers, @NotNull @Valid Near near,
                   @JsonProperty("rider_capacity") @NotNull @Positive Integer capacity) {}
    record Rider(UUID id, String token, int capacity) {}
    record Actor(UUID id, String token) {}
    record Result(List<Rider> riders, List<Actor> restaurants, List<Actor> customers) {}

    private final Accounts accounts;
    private final JdbcTemplate db;
    private final RiderSeed seed;

    public EvalController(Accounts accounts, JdbcTemplate db, RiderSeed seed) {
        this.accounts = accounts;
        this.db = db;
        this.seed = seed;
    }

    @Transactional
    @PostMapping("/api/eval/actors")
    public Result actors(@Valid @RequestBody Request request) {
        var locations = new LinkedHashMap<UUID, Near>();
        var riders = new ArrayList<Rider>();
        for (int i = 0; i < request.riders(); i++) {
            Near point = request.near().offset();
            Actor actor = create(Role.RIDER, point, request.capacity());
            locations.put(actor.id(), point);
            riders.add(new Rider(actor.id(), actor.token(), request.capacity()));
        }
        var restaurants = IntStream.range(0, request.restaurants())
                .mapToObj(i -> create(Role.RESTAURANT, request.near().offset(), 2)).toList();
        var customers = IntStream.range(0, request.customers())
                .mapToObj(i -> create(Role.CUSTOMER, request.near(), 2)).toList();
        long ts = System.currentTimeMillis();
        locations.forEach((id, point) -> db.update("""
                UPDATE riders SET last_lat=?, last_lng=?, last_seen_at=to_timestamp(? / 1000.0) WHERE id=?
                """, point.lat(), point.lng(), ts, id));
        seed.publish(locations, ts);
        return new Result(riders, restaurants, customers);
    }

    private Actor create(Role role, Near point, int capacity) {
        var actor = accounts.create(UUID.randomUUID() + "@eval.invalid", null, role, "Eval " + role,
                point.lat(), point.lng(), capacity);
        return new Actor(actor.id(), actor.session().token());
    }
}
