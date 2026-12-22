package live.tomato.support;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import live.tomato.orders.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@RestController
class SupportController {
    private static final Pattern ID = Pattern.compile("(?i)\\b[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\\b");

    record Question(@JsonProperty("order_id") UUID orderId, @NotBlank @Size(max = 4000) String question) {
        UUID resolve() {
            if (orderId != null) {
                return orderId;
            }
            var match = ID.matcher(question);
            if (!match.find()) {
                throw new ResponseStatusException(BAD_REQUEST, "Provide an order ID in order_id or the question");
            }
            return UUID.fromString(match.group());
        }
    }

    record Reply(@JsonProperty("order_id") UUID orderId, String answer, Status status,
                 @JsonProperty("eta_seconds") long eta, @JsonProperty("delay_reason") String delayReason,
                 @JsonProperty("tools_called") List<String> toolsCalled) {}

    record Delay(UUID id, @JsonProperty("order_id") UUID orderId, @JsonProperty("reason_code") String reason,
                 String explanation, @JsonProperty("classified_at") Instant classifiedAt) {}

    private final OrderStore orders;
    private final JdbcTemplate db;
    private final ToolClient client;

    SupportController(OrderStore orders, JdbcTemplate db, ToolClient client) {
        this.orders = orders;
        this.db = db;
        this.client = client;
    }

    @PostMapping("/api/support/ask")
    Reply ask(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody Question question) {
        Order order = orders.load(question.resolve(), false);
        Actor.from(jwt).checkAccess(order);
        var tools = new SupportTools(order, db);
        var sections = client.run(question.question(), tools);
        String answer = tools.answer(sections);
        return new Reply(order.id(), answer, order.status(), order.etaSeconds(), tools.reason().code(), tools.called());
    }

    @GetMapping("/api/ops/delays")
    List<Delay> delays() {
        return db.query("""
                SELECT id,order_id,reason_code,explanation,classified_at
                FROM ops_delay_classifications ORDER BY classified_at DESC LIMIT 100
                """, (row, index) -> new Delay(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                row.getString(3), row.getString(4), row.getTimestamp(5).toInstant()));
    }
}
