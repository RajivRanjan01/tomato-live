package live.tomato.orders;

import java.util.UUID;
import live.tomato.auth.Role;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.FORBIDDEN;

public record Actor(UUID user, Role role, UUID id) {
    public static Actor from(Jwt jwt) {
        return new Actor(UUID.fromString(jwt.getSubject()), Role.valueOf(jwt.getClaimAsString("role")),
                UUID.fromString(jwt.getClaimAsString("actorId")));
    }

    public void checkAccess(Order order) {
        boolean allowed = switch (role) {
            case CUSTOMER -> user.equals(order.customerId());
            case RESTAURANT -> id.equals(order.restaurantId());
            case RIDER -> id.equals(order.assignedRiderId());
            case ADMIN -> true;
        };
        if (!allowed) {
            throw new ResponseStatusException(FORBIDDEN, "Order access denied");
        }
    }
}
