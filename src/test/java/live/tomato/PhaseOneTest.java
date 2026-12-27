package live.tomato;

import com.fasterxml.jackson.databind.*;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.*;
import org.springframework.context.annotation.Import;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.test.web.servlet.*;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.containers.*;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ActiveProfiles("test")
@AutoConfigureMockMvc
abstract class IntegrationTest {
    static final PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");
    static final GenericContainer<?> cache = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry props) {
        postgres.start();
        cache.start();
        props.add("spring.datasource.url", postgres::getJdbcUrl);
        props.add("spring.datasource.username", postgres::getUsername);
        props.add("spring.datasource.password", postgres::getPassword);
        props.add("spring.data.redis.url", () -> "redis://" + cache.getHost() + ":" + cache.getMappedPort(6379));
    }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;

    JsonNode request(String path, String body, int expected) throws Exception {
        var response = mvc.perform(post(path).contentType(APPLICATION_JSON).content(body))
                .andExpect(status().is(expected)).andReturn().getResponse();
        var node = json.readTree(response.getContentAsByteArray());
        if (expected >= 400) {
            checkError(node);
        }
        return node;
    }

    void checkError(JsonNode node) {
        assertThat(node.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("code", "message", "details", "timestamp");
        assertThat(node.path("code").asText()).isNotBlank();
        assertThat(node.path("message").asText()).isNotBlank();
        assertThat(node.path("details").isObject()).isTrue();
        Instant.parse(node.path("timestamp").asText());
    }
}

@SpringBootTest(properties = {"eval.hooks.enabled=false", "dispatch.scheduling=false"})
class DisabledEvalTest extends IntegrationTest {
    @Test
    void hidden() throws Exception {
        request("/api/eval/actors", "{}", 404);
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.paths['/api/eval/actors']").doesNotExist());
    }
}

@SpringBootTest(properties = {"eval.hooks.enabled=true", "dispatch.scheduling=false"})
@Import(PhaseOneTest.Probe.class)
class PhaseOneTest extends IntegrationTest {
    @RestController
    static class Probe {
        @GetMapping("/private")
        String authority(Authentication authentication) {
            return authentication.getAuthorities().iterator().next().getAuthority();
        }
    }

    static final String REGISTER = "/api/auth/register";
    static final String LOGIN = "/api/auth/login";
    static final String EVAL = "/api/eval/actors";
    static final String BODY = """
            {"riders":3,"restaurants":1,"customers":2,"near":{"lat":12.9716,"lng":77.5946},"rider_capacity":4}
            """;

    @Autowired JwtDecoder decoder;
    @Autowired JdbcTemplate db;
    @Autowired PasswordEncoder encoder;
    @Autowired StringRedisTemplate redis;

    @ParameterizedTest
    @ValueSource(strings = {"CUSTOMER", "RESTAURANT", "RIDER", "ADMIN"})
    void roles(String role) throws Exception {
        String email = role.toLowerCase(Locale.ROOT) + "@example.org";
        String body = json.writeValueAsString(Map.of("email", email, "password", "tomato123", "role", role));
        String subject;
        if (role.equals("ADMIN")) {
            request(REGISTER, body, 403);
            subject = UUID.randomUUID().toString();
            db.update("INSERT INTO users(id,email,password_hash,role,created_at) VALUES (?,?,?,?,now())",
                    UUID.fromString(subject), email, encoder.encode("tomato123"), role);
        } else {
            var registered = request(REGISTER, body, 200);
            subject = registered.at("/user/id").asText();
            assertThat(decoder.decode(registered.get("token").asText()).getSubject()).isEqualTo(subject);
            request(REGISTER, body, 409);
        }
        var login = request(LOGIN, body, 200);
        assertThat(login.at("/user/email").asText()).isEqualTo(email);
        assertThat(login.at("/user/role").asText()).isEqualTo(role);
        var token = decoder.decode(login.get("token").asText());
        assertThat(token.getSubject()).isEqualTo(subject);
        assertThat(token.getClaimAsString("role")).isEqualTo(role);
        String actor = switch (role) {
            case "RIDER" -> db.queryForObject("SELECT id FROM riders WHERE user_id=?", String.class, UUID.fromString(subject));
            case "RESTAURANT" -> db.queryForObject("SELECT id FROM restaurants WHERE owner_user_id=?", String.class, UUID.fromString(subject));
            default -> subject;
        };
        assertThat(token.getClaimAsString("actorId")).isEqualTo(actor);
        mvc.perform(get("/private").header("Authorization", "Bearer " + token.getTokenValue()))
                .andExpect(status().isOk()).andExpect(content().string("ROLE_" + role));
        request(LOGIN, body.replace("tomato123", "incorrect"), 401);
    }

    @Test
    void throttling() throws Exception {
        redis.opsForValue().set("rl:192.0.2.1", "100", java.time.Duration.ofSeconds(30));
        var response = mvc.perform(get("/private").with(req -> {
            req.setRemoteAddr("192.0.2.1");
            return req;
        })).andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "1"))
                .andReturn().getResponse();
        checkError(json.readTree(response.getContentAsByteArray()));
    }

    @Test
    void exemptRoutesAndRiderBudgetsSurviveAnExhaustedIp() throws Exception {
        String ip = "192.0.2.45";
        redis.opsForValue().set("rl:" + ip, "100", java.time.Duration.ofMinutes(1));
        RequestPostProcessor source = request -> {
            request.setRemoteAddr(ip);
            return request;
        };
        mvc.perform(get("/docs").with(source)).andExpect(status().is3xxRedirection());
        mvc.perform(get("/swagger-ui/index.html").with(source)).andExpect(status().isOk());
        mvc.perform(get("/v3/api-docs/swagger-config").with(source)).andExpect(status().isOk());
        mvc.perform(get("/v3/api-docs").with(source)).andExpect(status().isOk());
        mvc.perform(get("/actuator/health").with(source)).andExpect(status().isOk());
        mvc.perform(post("/api/payments/webhook").with(source).content("{}")).andExpect(status().isUnauthorized());
        var response = mvc.perform(post(EVAL).with(source).contentType(APPLICATION_JSON)
                        .content(BODY.replace("\"riders\":3", "\"riders\":100")))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(redis.opsForValue().get("rl:" + ip)).isEqualTo("100");
        var riders = json.readTree(response.getContentAsByteArray()).get("riders");
        assertThat(riders.size()).isEqualTo(100);
        for (var rider : riders) {
            String path = "/api/riders/" + rider.get("id").asText() + "/location";
            mvc.perform(post(path).with(source).header("Authorization", "Bearer " + rider.get("token").asText())
                    .contentType(APPLICATION_JSON).content("{\"lat\":1,\"lng\":2}")).andExpect(status().isOk());
        }
        String path = "/api/riders/" + riders.get(0).get("id").asText() + "/location";
        redis.opsForValue().set("rl:" + path, "10", java.time.Duration.ofSeconds(1));
        mvc.perform(post(path).with(source)).andExpect(status().isTooManyRequests())
                .andExpect(header().string("Retry-After", "1"));
        mvc.perform(get(path).with(source)).andExpect(status().isTooManyRequests());
        mvc.perform(post("/api/payments/webhook/extra").with(source)).andExpect(status().isTooManyRequests());
    }

    @Test
    void publicRoutes() throws Exception {
        mvc.perform(get("/docs")).andExpect(status().is3xxRedirection());
        mvc.perform(get("/v3/api-docs")).andExpect(status().isOk())
                .andExpect(jsonPath("$.servers.length()").value(1))
                .andExpect(jsonPath("$.servers[0].url").value("/"))
                .andExpect(jsonPath("$.paths['/api/eval/actors']").exists());
        mvc.perform(get("/actuator/health")).andExpect(status().isOk());
        request("/api/payments/webhook", "{}", 401);
    }

    @Test
    void errors() throws Exception {
        request("/private", "{}", 401);
        request(REGISTER, "{}", 400);
        request(REGISTER, """
                {"role":1,"email":"enum@example.org","password":"secret"}
                """, 400);
        request(EVAL, BODY.replace(":3,", ":3.2,"), 400);
        request(EVAL, BODY.replace(":4}", ":0}"), 400);
        var response = mvc.perform(get("/private").header("Authorization", "Bearer invalid"))
                .andExpect(status().isUnauthorized()).andReturn().getResponse();
        checkError(json.readTree(response.getContentAsByteArray()));
    }

    @Test
    void publicRootRedirectsToSwaggerAndProtectedRoutesRequireLogin() throws Exception {
        mvc.perform(get("/")).andExpect(status().isFound()).andExpect(redirectedUrl("/docs"));
        mvc.perform(post("/")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/orders")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/ops/delays")).andExpect(status().isUnauthorized());
    }

    @Test
    void immediateLocations() throws Exception {
        long start = System.currentTimeMillis();
        var result = request(EVAL, BODY, 200);
        assertThat(result.properties()).extracting(Map.Entry::getKey)
                .containsExactlyInAnyOrder("riders", "restaurants", "customers");
        Map<String, Integer> counts = Map.of("riders", 3, "restaurants", 1, "customers", 2);
        for (String group : counts.keySet()) {
            assertThat(result.get(group).size()).isEqualTo(counts.get(group));
            for (var entry : result.get(group)) {
                String id = entry.get("id").asText();
                var jwt = decoder.decode(entry.get("token").asText());
                assertThat(jwt.getClaimAsString("actorId")).isEqualTo(id);
                assertThat(jwt.getClaimAsString("role")).isEqualTo(group.substring(0, group.length()-1).toUpperCase(Locale.ROOT));
                if (!group.equals("riders")) {
                    assertThat(entry.size()).isEqualTo(2);
                    continue;
                }
                assertThat(entry.size()).isEqualTo(3);
                assertThat(entry.get("capacity").asInt()).isEqualTo(4);
                var point = redis.opsForGeo().position("riders:geo", id).getFirst();
                var loc = redis.opsForHash().entries("rider:loc:" + id);
                assertThat(point.getX()).isCloseTo(Double.parseDouble(loc.get("lng").toString()), within(0.00001));
                assertThat(point.getY()).isCloseTo(Double.parseDouble(loc.get("lat").toString()), within(0.00001));
                long ts = Long.parseLong(loc.get("ts").toString());
                assertThat(ts).isBetween(start, System.currentTimeMillis());
                assertThat(redis.opsForZSet().score("riders:last_seen", id)).isEqualTo((double) ts);
                assertThat(db.queryForObject("SELECT capacity FROM riders WHERE online AND id=? AND user_id=?",
                        Integer.class, UUID.fromString(id), UUID.fromString(jwt.getSubject()))).isEqualTo(4);
            }
        }
    }
}
