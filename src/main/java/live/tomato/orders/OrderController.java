package live.tomato.orders;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import live.tomato.auth.Role;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api/orders")
public class OrderController {
    record Change(@NotNull Status status, String reason) {}

    private final OrderService service;
    private final OrderStore store;

    public OrderController(OrderService service, OrderStore store) {
        this.service = service;
        this.store = store;
    }

    @PostMapping
    Order place(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") String key,
                @Valid @RequestBody Placement request) {
        Actor actor = Actor.from(jwt);
        if (actor.role() != Role.CUSTOMER && actor.role() != Role.ADMIN) {
            throw new ResponseStatusException(FORBIDDEN, "Only customers and admins may place orders");
        }
        if (key.isBlank()) {
            throw new ResponseStatusException(BAD_REQUEST, "Idempotency-Key must not be blank");
        }
        try {
            return service.place(actor, key, request);
        } catch (DataIntegrityViolationException error) {
            return store.original(actor.user(), key).orElseThrow(() -> error);
        }
    }

    @GetMapping("/{id}")
    Order get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        Order order = store.load(id, false);
        Actor.from(jwt).checkAccess(order);
        return order;
    }

    @PostMapping("/{id}/status")
    Order change(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody Change request) {
        return service.change(Actor.from(jwt), id, request.status(), request.reason());
    }
}
