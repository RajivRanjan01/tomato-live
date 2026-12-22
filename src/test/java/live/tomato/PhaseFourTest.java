package live.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.MediaType.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"eval.hooks.enabled=true", "dispatch.scheduling=false", "LLM_API_KEY="})
class PhaseFourTest extends IntegrationTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder passwords;
    private UUID id;
    private UUID rider;
    private String customer;
    private String stranger;
    private String riderToken;
    private String restaurant;

    @BeforeEach
    void prepare() throws Exception {
        var actors = request("/api/eval/actors", PhaseOneTest.BODY, 200);
        customer = actors.at("/customers/0/token").asText();
        stranger = actors.at("/customers/1/token").asText();
        restaurant = actors.at("/restaurants/0/token").asText();
        riderToken = actors.at("/riders/0/token").asText();
        rider = UUID.fromString(actors.at("/riders/0/id").asText());
        var order = send(post("/api/orders").header("Idempotency-Key", UUID.randomUUID().toString())
                .content(json.writeValueAsBytes(Map.of("restaurant_id", actors.at("/restaurants/0/id"),
                        "dropoff_lat", 12.98, "dropoff_lng", 77.6, "total", 10))), customer, 200);
        id = UUID.fromString(order.get("id").asText());
    }

    private JsonNode send(MockHttpServletRequestBuilder request, String token, int expected) throws Exception {
        var response = mvc.perform(request.header("Authorization", "Bearer " + token).contentType(APPLICATION_JSON))
                .andExpect(status().is(expected)).andReturn().getResponse();
        return json.readTree(response.getContentAsByteArray());
    }

    private JsonNode ask(String token, int expected) throws Exception {
        return send(post("/api/support/ask").content(json.writeValueAsBytes(Map.of("question", "Where is " + id + "?"))),
                token, expected);
    }

    private void change(String status) throws Exception {
        send(post("/api/orders/" + id + "/status").content(json.writeValueAsBytes(Map.of("status", status))),
                riderToken, 200);
    }

    private JsonNode event(BufferedReader reader, String name) throws IOException {
        assertThat(reader.readLine()).isEqualTo("event:" + name);
        String data = reader.readLine();
        assertThat(data).startsWith("data:");
        assertThat(reader.readLine()).isEmpty();
        return json.readTree(data.substring(5));
    }

    @Test
    @Timeout(40)
    void snapshotLivePingHeartbeatAndTerminalClose() throws Exception {
        db.update("UPDATE orders SET status='READY',payment_status='PAID',assigned_rider_id=? WHERE id=?", rider, id);
        db.update("UPDATE riders SET active_order_count=1 WHERE id=?", rider);
        change("PICKED_UP");
        URI uri = URI.create("http://localhost:" + port + "/api/orders/" + id + "/track?token=" + customer);
        var request = HttpRequest.newBuilder(uri).header("Accept", TEXT_EVENT_STREAM_VALUE)
                .timeout(Duration.ofSeconds(10)).build();
        try (var client = HttpClient.newHttpClient()) {
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith(TEXT_EVENT_STREAM_VALUE);
            try (var reader = new BufferedReader(new InputStreamReader(response.body(), UTF_8))) {
                var snapshot = event(reader, "snapshot");
                assertThat(snapshot.get("order_id").asText()).isEqualTo(id.toString());
                assertThat(snapshot.get("rider_id").asText()).isEqualTo(rider.toString());
                assertThat(snapshot.get("status").asText()).isEqualTo("PICKED_UP");
                assertThat(snapshot.get("payment_status").asText()).isEqualTo("PAID");
                assertThat(snapshot.get("lat").isNumber()).isTrue();
                assertThat(snapshot.get("eta_seconds").asLong()).isPositive();
                send(post("/api/riders/" + rider + "/location").content("""
                        {"lat":12.98,"lng":77.6}
                        """), riderToken, 200);
                var update = event(reader, "location");
                assertThat(update.get("lat").asDouble()).isEqualTo(12.98);
                assertThat(update.get("lng").asDouble()).isEqualTo(77.6);
                assertThat(update.get("eta_seconds").asLong()).isZero();
                assertThat(reader.readLine()).isEqualTo(": ping");
                assertThat(reader.readLine()).isEmpty();
                change("DELIVERED");
                var terminal = event(reader, "status");
                assertThat(terminal.get("status").asText()).isEqualTo("DELIVERED");
                assertThat(terminal.get("eta_seconds").asLong()).isZero();
                assertThat(reader.readLine()).isNull();
            }
        }
    }

    @Test
    void rejectsCrossCustomerAndNonCustomerSupportBeforeWriting() throws Exception {
        ask(stranger, 403);
        ask(restaurant, 403);
        ask(riderToken, 403);
        send(get("/api/orders/" + id + "/track").queryParam("token", customer).accept(TEXT_EVENT_STREAM), stranger, 403);
        send(get("/api/ops/delays"), customer, 403);
        assertThat(db.queryForObject("SELECT count(*) FROM ops_delay_classifications WHERE order_id=?", Integer.class, id))
                .isZero();
    }

    @Test
    void groundedSupportAndAdminHistory() throws Exception {
        var placed = ask(customer, 200);
        assertThat(placed.path("order_id").asText()).isEqualTo(id.toString());
        assertThat(placed.path("status").asText()).isEqualTo("PLACED");
        assertThat(placed.path("delay_reason").asText()).isEqualTo("PAYMENT_PENDING");
        assertThat(placed.path("eta_seconds")).isEqualTo(send(get("/api/orders/" + id), customer, 200).get("eta_seconds"));
        assertThat(placed.path("answer").asText()).contains("PLACED", placed.get("eta_seconds").asText());
        assertThat(placed.path("tools_called")).isEqualTo(json.valueToTree(List.of("get_order_status",
                "get_dispatch_attempts", "get_live_eta", "classify_delay_reason")));
        db.update("UPDATE orders SET status='ACCEPTED',payment_status='PAID',accepted_at=now()-interval '1 hour' WHERE id=?", id);
        assertThat(ask(customer, 200).path("delay_reason").asText()).isEqualTo("KITCHEN_DELAY");
        db.update("UPDATE orders SET status='READY',ready_at=now() WHERE id=?", id);
        assertThat(ask(customer, 200).path("delay_reason").asText()).isEqualTo("NO_RIDERS_NEARBY");
        db.update("""
                INSERT INTO dispatch_offers(id,order_id,rider_id,status,created_at,expires_at)
                VALUES (?,?,?,'EXPIRED',now()-interval '1 minute',now()-interval '30 seconds')
                """, UUID.randomUUID(), id, rider);
        assertThat(ask(customer, 200).path("delay_reason").asText()).isEqualTo("RIDER_OFFERS_TIMED_OUT");
        db.update("UPDATE orders SET status='PICKED_UP',picked_up_at=now()-interval '1 hour' WHERE id=?", id);
        assertThat(ask(customer, 200).path("delay_reason").asText()).isEqualTo("IN_TRANSIT_DELAY");
        db.update("UPDATE orders SET status='DELIVERED',delivered_at=now() WHERE id=?", id);
        String email = UUID.randomUUID() + "@example.org";
        db.update("INSERT INTO users(id,email,password_hash,role,created_at) VALUES (?,?,?,'ADMIN',now())",
                UUID.randomUUID(), email, passwords.encode("admin-test"));
        String admin = request("/api/auth/login", json.writeValueAsString(Map.of("email", email, "password", "admin-test")),
                200).get("token").asText();
        var reply = send(post("/api/support/ask").content(json.writeValueAsBytes(Map.of("order_id", id,
                "question", "Is it late?"))), admin, 200);
        assertThat(reply.get("delay_reason").asText()).isEqualTo("ON_TIME");
        assertThat(reply.get("eta_seconds").asLong()).isZero();
        var history = send(get("/api/ops/delays"), admin, 200);
        assertThat(history.at("/0/order_id").asText()).isEqualTo(id.toString());
        assertThat(history.at("/0/reason_code").asText()).isEqualTo("ON_TIME");
        assertThat(history.size()).isGreaterThanOrEqualTo(6);
    }
}
