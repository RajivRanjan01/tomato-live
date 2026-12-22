package live.tomato;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"eval.hooks.enabled=true", "dispatch.scheduling=false",
        "LLM_API_KEY=local-stub-key", "LLM_MODEL=test-model"})
class ToolCallingTest extends IntegrationTest {
    private static final HttpServer server;
    static {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.start();
        } catch (IOException error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    @DynamicPropertySource
    static void endpoint(DynamicPropertyRegistry properties) {
        properties.add("LLM_BASE_URL", () -> "http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void stop() {
        server.stop(0);
    }

    @Autowired JdbcTemplate db;

    @Test
    void exchangesScopedToolCallsAndRendersOnlyVerifiedFacts() throws Exception {
        var actors = request("/api/eval/actors", PhaseOneTest.BODY, 200);
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO orders(id,customer_id,restaurant_id,idempotency_key,status,total,pickup_lat,pickup_lng,
                                   dropoff_lat,dropoff_lng,placed_at,updated_at)
                VALUES (?,?,?,?,'PLACED',10,12,77,12,77,now(),now())
                """, id, UUID.fromString(actors.at("/customers/0/id").asText()),
                UUID.fromString(actors.at("/restaurants/0/id").asText()), id.toString());
        var requests = new CopyOnWriteArrayList<JsonNode>();
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                if (!"Bearer local-stub-key".equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                var request = json.readTree(exchange.getRequestBody());
                requests.add(request);
                var message = json.createObjectNode().put("role", "assistant");
                if (requests.size() == 1) {
                    var calls = message.putArray("tool_calls");
                    for (var definition : request.get("tools")) {
                        String name = definition.at("/function/name").asText();
                        calls.addObject().put("id", "call_" + name).put("type", "function")
                                .putObject("function").put("name", name)
                                .put("arguments", json.writeValueAsString(Map.of("order_id", id)));
                    }
                } else {
                    message.put("content", "[\"delay\",\"DELIVERED in 2 seconds\",\"eta\"]");
                }
                byte[] body = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", message))));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        var response = mvc.perform(post("/api/support/ask").contentType(APPLICATION_JSON)
                .header("Authorization", "Bearer " + actors.at("/customers/0/token").asText())
                .content(json.writeValueAsBytes(Map.of("order_id", id, "question", "Why is this delayed?"))))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(requests).hasSize(2);
        assertThat(requests.getFirst().path("model").asText()).isEqualTo("test-model");
        assertThat(requests.getLast().get("messages").valueStream()
                .filter(m -> "tool".equals(m.path("role").asText())).count()).isEqualTo(4);
        var reply = json.readTree(response.getContentAsByteArray());
        assertThat(reply.get("answer").asText()).startsWith("Payment has not been confirmed.")
                .contains("PLACED", "300 seconds").doesNotContain("DELIVERED");
        assertThat(db.queryForObject("SELECT count(*) FROM ops_delay_classifications WHERE order_id=?", Integer.class, id))
                .isOne();
    }
}
