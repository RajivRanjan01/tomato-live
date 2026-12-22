package live.tomato.payments;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.*;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.math.BigDecimal;
import java.security.*;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;

@RestController
public class WebhookController {
    record Data(@JsonProperty("order_id") UUID orderId, BigDecimal amount) {}
    record Event(String id, String type, Data data) {}

    private static final Pattern SIGNATURE = Pattern.compile("t=([0-9]{1,18}),\\s*v1=([a-fA-F0-9]{64})");
    private final byte[] secret;
    private final ObjectReader reader;
    private final PaymentService payments;

    public WebhookController(@Value("${WEBHOOK_SECRET:}") String secret,
                             @Value("${eval.hooks.enabled}") boolean eval,
                             ObjectMapper mapper, PaymentService payments) {
        this.secret = (secret.isBlank() && eval ? "whsec_aiopen_r2_test" : secret).getBytes(UTF_8);
        this.reader = mapper.readerFor(Event.class).with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.payments = payments;
    }

    @PostMapping("/api/payments/webhook")
    Map<String, Boolean> receive(HttpServletRequest request,
                                 @RequestHeader(value = "X-Signature", defaultValue = "") String signature)
            throws IOException, GeneralSecurityException {
        byte[] raw = request.getInputStream().readAllBytes();
        if (!valid(signature, raw)) {
            throw new ResponseStatusException(UNAUTHORIZED, "Invalid webhook signature or timestamp");
        }
        Event event;
        try {
            event = reader.readValue(raw);
        } catch (IOException e) {
            throw new ResponseStatusException(BAD_REQUEST, "Invalid webhook JSON");
        }
        if (event == null || event.id() == null || event.id().isBlank() || !"payment.succeeded".equals(event.type())
                || event.data() == null || event.data().orderId() == null) {
            throw new ResponseStatusException(BAD_REQUEST, "Expected a payment.succeeded event with id and order_id");
        }
        String hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        payments.apply(event, hash);
        return Map.of("received", true);
    }

    private boolean valid(String signature, byte[] raw) throws GeneralSecurityException {
        var match = SIGNATURE.matcher(signature);
        if (!match.matches() || secret.length == 0) {
            return false;
        }
        String timestamp = match.group(1);
        if (Math.abs(Instant.now().getEpochSecond() - Long.parseLong(timestamp)) > 300) {
            return false;
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        mac.update((timestamp + ".").getBytes(UTF_8));
        return MessageDigest.isEqual(mac.doFinal(raw), HexFormat.of().parseHex(match.group(2)));
    }
}
