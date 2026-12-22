package live.tomato.dispatch;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import live.tomato.locations.RiderLocations;
import live.tomato.orders.Order;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/riders/{id}")
public class RiderController {
    record Location(@NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
                    @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {}

    private final OfferService offers;
    private final RiderLocations locations;

    RiderController(OfferService offers, RiderLocations locations) {
        this.offers = offers;
        this.locations = locations;
    }

    private void authorize(Jwt jwt, UUID id) {
        String role = jwt.getClaimAsString("role");
        if (!"ADMIN".equals(role) && !("RIDER".equals(role) && id.toString().equals(jwt.getClaimAsString("actorId")))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Rider access denied");
        }
    }

    @PostMapping("/location")
    Map<String, Long> ping(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @Valid @RequestBody Location body) {
        authorize(jwt, id);
        return Map.of("ts", locations.ping(id, body.lat(), body.lng()));
    }

    @GetMapping("/offers")
    Map<String, List<OfferService.Summary>> offers(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
        authorize(jwt, id);
        return Map.of("offers", offers.active(id));
    }

    @PostMapping("/offers/{offerId}/accept")
    Order accept(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id, @PathVariable UUID offerId) {
        authorize(jwt, id);
        return offers.accept(id, offerId);
    }
}
