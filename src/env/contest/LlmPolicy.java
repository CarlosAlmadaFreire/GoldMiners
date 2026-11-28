package contest;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonObject;
import javax.json.JsonValue;

/** The model selects one action from the miner's own observations. */
final class LlmPolicy {
    private static final List<String> ACTIONS = List.of("up", "down", "left", "right", "pick", "drop", "skip");
    private static final String INSTRUCTIONS = """
            You control one Gold Miners miner. Maximize the value delivered to any depot
            before turns_remaining reaches zero. A move changes one coordinate: left x-1,
            right x+1, up y-1, down y+1. Obstacles, occupied cells and map boundaries
            block movement. pick collects an ore at your current cell if capacity allows.
            drop delivers your entire cargo at a depot. Explore unknown cells if useful.
            visible contains current observations. known is your private map and may be stale.
            Account for the remaining actions needed to move, pick and drop.
            Return exactly one action for the current turn.
            """;

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final URI endpoint;
    private final String apiKey;
    private final String model;

    LlmPolicy(URI endpoint, String apiKey, String model) {
        this.endpoint = endpoint;
        this.apiKey = apiKey;
        this.model = model;
    }

    static LlmPolicy fromEnvironment() {
        String key = System.getenv("OPENAI_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("Variante E requer OPENAI_API_KEY. Preencha o .env para rodar com Docker.");
        }
        String model = System.getenv("OPENAI_MODEL");
        return new LlmPolicy(URI.create("https://api.openai.com/v1/responses"), key.trim(),
                model == null || model.isBlank() ? "gpt-4.1-mini" : model.trim());
    }

    String action(String miner, Config config, Game.View view, Collection<Game.Cell> known) {
        long start = System.nanoTime();
        String action = "skip";
        String status = "ok";
        try {
            HttpRequest request = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + apiKey)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(payload(config, view, known).toString()))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) {
                action = parseAction(response.body());
            } else {
                status = "http_" + response.statusCode();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            status = "interrupted";
        } catch (IOException e) {
            status = e instanceof java.net.http.HttpTimeoutException ? "timeout" : "network_error";
        } catch (RuntimeException e) {
            status = "invalid_response";
        }
        System.out.printf("LLM_DECISION miner=%s round=%d action=%s status=%s elapsed_ms=%d%n",
                miner, view.round(), action, status, (System.nanoTime() - start) / 1_000_000);
        return action;
    }

    private JsonObject payload(Config config, Game.View view, Collection<Game.Cell> known) {
        var depots = Json.createArrayBuilder();
        config.depots.forEach(p -> depots.add(position(p)));
        var cargo = Json.createArrayBuilder();
        view.cargo().forEach(ore -> cargo.add(Json.createObjectBuilder().add("type", ore.type()).add("value", ore.value())));
        var state = Json.createObjectBuilder()
                .add("width", config.width).add("height", config.height)
                .add("turns_remaining", config.steps - view.round()).add("position", position(view.pos()))
                .add("cargo", cargo).add("capacity", config.capacity).add("depots", depots)
                .add("previous_result", view.result())
                .add("visible", cells(view.cells(), true)).add("known", cells(known, false))
                .build();
        var choices = Json.createArrayBuilder();
        ACTIONS.forEach(choices::add);
        var schema = Json.createObjectBuilder().add("type", "object").add("additionalProperties", false)
                .add("required", Json.createArrayBuilder().add("action"))
                .add("properties", Json.createObjectBuilder().add("action",
                        Json.createObjectBuilder().add("type", "string").add("enum", choices)));
        return Json.createObjectBuilder()
                .add("model", model).add("store", false).add("max_output_tokens", 64)
                .add("instructions", INSTRUCTIONS).add("input", state.toString())
                .add("text", Json.createObjectBuilder().add("format", Json.createObjectBuilder()
                        .add("type", "json_schema").add("name", "miner_action").add("strict", true).add("schema", schema)))
                .build();
    }

    private static JsonObject position(Game.Pos p) {
        return Json.createObjectBuilder().add("x", p.x()).add("y", p.y()).build();
    }

    private static JsonArray cells(Collection<Game.Cell> cells, boolean visible) {
        var array = Json.createArrayBuilder();
        cells.stream().sorted(Comparator.comparingInt((Game.Cell c) -> c.pos().y())
                .thenComparingInt(c -> c.pos().x())).forEach(c -> {
            var cell = Json.createObjectBuilder().add("position", position(c.pos())).add("obstacle", c.obstacle());
            if (visible) cell.add("occupied", c.occupant() >= 0);
            if (c.ore() != null) cell.add("ore", c.ore().type()).add("value", c.ore().value());
            array.add(cell);
        });
        return array.build();
    }

    private static String parseAction(String body) {
        JsonObject response = readObject(body);
        if ("completed".equals(response.getString("status", ""))) {
            for (JsonValue item : response.getJsonArray("output")) {
                JsonObject message = item.asJsonObject();
                if (!"message".equals(message.getString("type", ""))) continue;
                for (JsonValue part : message.getJsonArray("content")) {
                    JsonObject content = part.asJsonObject();
                    if (!"output_text".equals(content.getString("type", ""))) continue;
                    String action = readObject(content.getString("text")).getString("action", "");
                    if (ACTIONS.contains(action)) return action;
                }
            }
        }
        throw new IllegalArgumentException("Invalid model action");
    }

    private static JsonObject readObject(String json) {
        try (var reader = Json.createReader(new StringReader(json))) {
            return reader.readObject();
        }
    }
}
