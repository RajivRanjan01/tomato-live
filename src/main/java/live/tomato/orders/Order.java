package live.tomato.orders;

import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import com.fasterxml.jackson.databind.annotation.JsonNaming;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
public record Order(UUID id, UUID customerId, UUID restaurantId, UUID assignedRiderId,
                    Status status, String paymentStatus, BigDecimal total, BigDecimal surgeMultiplier,
                    double pickupLat, double pickupLng, double dropoffLat, double dropoffLng,
                    Instant placedAt, Instant acceptedAt, Instant readyAt, Instant pickedUpAt,
                    Instant deliveredAt, Instant cancelledAt, Instant updatedAt,
                    String cancellationReason, long etaSeconds) {}
