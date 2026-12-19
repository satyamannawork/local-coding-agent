package dev.localagent.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Minimal Ollama HTTP client: model list and streaming /api/chat with tool calls. */
public final class OllamaClient {
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private OllamaClient() {}

    public static final class ChatResult {
        public String content = "";
        public final List<Map<String, Object>> toolCalls = new ArrayList<>();
    }

    public static final class OllamaException extends IOException {
        public final int status;

        public OllamaException(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    private static String base(String url) {
        String u = url == null ? "" : url.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        return u;
    }

    public static List<String> listModels(String baseUrl) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base(baseUrl) + "/api/tags"))
                .timeout(Duration.ofSeconds(8)).GET().build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new OllamaException(resp.statusCode(), "Ollama returned HTTP " + resp.statusCode());
        List<String> names = new ArrayList<>();
        List<Object> models = Json.asList(Json.asObj(Json.parse(resp.body())).get("models"));
        if (models != null) {
            for (Object m : models) {
                String n = Json.str(Json.asObj(m), "name");
                if (n != null) names.add(n);
            }
        }
        java.util.Collections.sort(names);
        return names;
    }

    /**
     * What a model can do according to Ollama ("completion", "tools", "vision", "thinking"...).
     * Returns null when this Ollama version does not report capabilities.
     */
    public static java.util.Set<String> capabilities(String baseUrl, String model) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base(baseUrl) + "/api/show"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(Json.obj("model", model)), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) throw new OllamaException(resp.statusCode(), "Ollama returned HTTP " + resp.statusCode() + " for " + model);
        List<Object> caps = Json.asList(Json.asObj(Json.parse(resp.body())).get("capabilities"));
        if (caps == null) return null;
        java.util.Set<String> out = new java.util.HashSet<>();
        for (Object c : caps) if (c instanceof String) out.add((String) c);
        return out;
    }

    /**
     * Streams one chat completion. {@code streamHolder} lets another thread close the response
     * stream to cancel. Content tokens are pushed to {@code onToken} as they arrive.
     */
    public static ChatResult chat(String baseUrl, Map<String, Object> body,
                                  Consumer<String> onToken,
                                  AtomicReference<InputStream> streamHolder) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(base(baseUrl) + "/api/chat"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<InputStream> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofInputStream());
        InputStream in = resp.body();
        streamHolder.set(in);
        try {
            if (resp.statusCode() != 200) {
                String err = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                String msg = err;
                try {
                    String e = Json.str(Json.asObj(Json.parse(err)), "error");
                    if (e != null) msg = e;
                } catch (RuntimeException ignored) {
                    // not JSON; keep raw
                }
                throw new OllamaException(resp.statusCode(), msg);
            }
            ChatResult result = new ChatResult();
            StringBuilder content = new StringBuilder();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isBlank()) continue;
                Map<String, Object> chunk = Json.asObj(Json.parse(line));
                if (chunk == null) continue;
                String err = Json.str(chunk, "error");
                if (err != null) throw new OllamaException(500, err);
                Map<String, Object> msg = Json.asObj(chunk.get("message"));
                if (msg != null) {
                    String c = Json.str(msg, "content");
                    if (c != null && !c.isEmpty()) {
                        content.append(c);
                        onToken.accept(c);
                    }
                    List<Object> tcs = Json.asList(msg.get("tool_calls"));
                    if (tcs != null) {
                        for (Object tc : tcs) {
                            Map<String, Object> m = Json.asObj(tc);
                            if (m != null) result.toolCalls.add(m);
                        }
                    }
                }
                if (Json.bool(chunk, "done", false)) break;
            }
            result.content = content.toString();
            return result;
        } finally {
            streamHolder.set(null);
            try {
                in.close();
            } catch (IOException ignored) {
                // already closed by cancel
            }
        }
    }
}
