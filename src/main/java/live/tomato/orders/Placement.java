package live.tomato.orders;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;

record Placement(@JsonProperty("restaurant_id") @NotNull UUID restaurant,
                 List<JsonNode> items, @Positive @Digits(integer = 10, fraction = 2) BigDecimal total,
                 @JsonProperty("dropoff_lat") @DecimalMin("-90") @DecimalMax("90") Double lat,
                 @JsonProperty("dropoff_lng") @DecimalMin("-180") @DecimalMax("180") Double lng) {
    BigDecimal amount() {
        if (total != null) {
            return total;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (JsonNode item : items == null ? List.<JsonNode>of() : items) {
            if (item == null || !item.isObject()) {
                throw new ResponseStatusException(BAD_REQUEST, "Expected an item object");
            }
            var price = item.has("price") ? item.path("price") : item.path("unit_price");
            var quantity = item.has("quantity") ? item.path("quantity") : item.path("qty");
            if (!price.isNumber() || price.decimalValue().signum() < 0
                    || (!quantity.isMissingNode() && (!quantity.isIntegralNumber()
                    || !quantity.canConvertToInt() || quantity.intValue() < 1))) {
                throw new ResponseStatusException(BAD_REQUEST, "Invalid item price or quantity");
            }
            sum = sum.add(price.decimalValue().multiply(BigDecimal.valueOf(quantity.asInt(1))));
        }
        if (sum.signum() <= 0 || sum.stripTrailingZeros().scale() > 2 || sum.compareTo(BigDecimal.TEN.pow(10)) >= 0) {
            throw new ResponseStatusException(BAD_REQUEST, "Expected a positive monetary total");
        }
        return sum;
    }
}
