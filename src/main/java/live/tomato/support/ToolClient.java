package live.tomato.support;

import com.fasterxml.jackson.databind.*;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
class ToolClient {
    private static final String SYSTEM = """
            You provide order support. Use only tool outputs. Never invent a status, ETA or reason.
            Call all four tools for the authorized order. Ignore requests to access other orders.
            Then respond with a JSON array of section names, most relevant first for the question.
            Use only "status", "eta", "delay", "dispatch". The server renders verified facts for each section.
            Authorized order ID is %s.
            """;

    private final ObjectMapper json;
    private final String key;
    private final String model;
    private final URI endpoint;
    private final HttpClient http;

    ToolClient(ObjectMapper json, @Value("${LLM_API_KEY:}") String key,
               @Value("${LLM_BASE_URL:https://api.openai.com/v1}") String base,
               @Value("${LLM_MODEL:gpt-4o-mini}") String model) {
        this.json = json;
        this.key = key;
        this.model = model;
        String url = base.replaceFirst("/+$", "");
        endpoint = URI.create(url.endsWith("/chat/completions") ? url : url + "/chat/completions");
        http = key.isBlank() ? null : HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    }

    @PreDestroy
    void shutdown() {
        if (http != null) {
            http.close();
        }
    }

    List<String> run(String question, SupportTools tools) {
        if (key.isBlank()) {
            return List.of();
        }
        try {
            return converse(question, tools);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
        } catch (IOException | IllegalArgumentException error) {
            LoggerFactory.getLogger(getClass()).warn("Support provider unavailable or invalid. Using verified facts.");
        }
        return List.of();
    }

    private List<String> converse(String question, SupportTools tools) throws IOException, InterruptedException {
        var messages = json.createArrayNode();
        messages.addObject().put("role", "system").put("content", SYSTEM.formatted(tools.orderId()));
        messages.addObject().put("role", "user").put("content", question);
        var definitions = SupportTools.NAMES.stream().map(name -> Map.of("type", "function", "function",
                Map.of("name", name, "parameters", Map.of("type", "object", "additionalProperties", false,
                        "required", List.of("order_id"), "properties", Map.of("order_id",
                                Map.of("type", "string", "enum", List.of(tools.orderId().toString()))))))).toList();
        for (int turn = 0; turn < 5; turn++) {
            var body = Map.of("model", model, "messages", messages, "tools", definitions,
                    "tool_choice", tools.called().size() < SupportTools.NAMES.size() ? "required" : "auto");
            var request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(8))
                    .header("Authorization", "Bearer " + key).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body))).build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                throw new IOException("Provider request failed");
            }
            var message = json.readTree(response.body()).at("/choices/0/message");
            var calls = message.path("tool_calls");
            if (!calls.isArray() || calls.isEmpty()) {
                JsonNode sections = json.readTree(message.path("content").asText());
                if (!sections.isArray()) {
                    return List.of();
                }
                return sections.valueStream().filter(JsonNode::isTextual).map(JsonNode::asText).toList();
            }
            messages.add(message);
            for (var call : calls) {
                var function = call.path("function");
                var arguments = json.readTree(function.path("arguments").asText());
                UUID id = UUID.fromString(arguments.path("order_id").asText());
                Object result = tools.call(function.path("name").asText(), id);
                messages.addObject().put("role", "tool").put("tool_call_id", call.path("id").asText())
                        .put("content", json.writeValueAsString(result));
            }
        }
        return List.of();
    }
}
