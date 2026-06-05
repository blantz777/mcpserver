package com.lantz.mcp.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.config.LocalConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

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

/**
 * Generic Ollama streaming infrastructure — no cluster-specific logic.
 *
 * <p>Owns the direct HTTP connection to the fast Ollama model, the
 * {@link ChunkHandler} callback contract, and the timeout utility.
 * Model URL, name, and timeout are sourced from {@link LocalConfig} so
 * this class has no {@code @Value} bindings of its own.</p>
 */
@Component
public class OllamaUtils {

    private static final Logger log = LoggerFactory.getLogger(OllamaUtils.class);

    private final LocalConfig  localConfig;
    private final ObjectMapper mapper = new ObjectMapper();

    public OllamaUtils(LocalConfig localConfig) {
        this.localConfig = localConfig;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /** Token-stream callback passed to {@link #ollamaStream}. */
    @FunctionalInterface
    public interface ChunkHandler {
        void handle(String text, boolean done) throws IOException;
    }

    /**
     * Opens a streaming {@code /api/chat} call to Ollama, invokes {@code handler}
     * for each token, and returns the total token count.
     */
    public int ollamaStream(String prompt, ChunkHandler handler) throws Exception {
        String url     = localConfig.getDefaultModelUrl();
        String model   = localConfig.getDefaultModelName();
        long   timeout = parseTimeoutSecs(localConfig.getDefaultModelTimeout(), 180);

        ObjectNode sysMsg  = mapper.createObjectNode().put("role", "system").put("content", localConfig.getSystemMessage());
        ObjectNode userMsg = mapper.createObjectNode().put("role", "user").put("content", prompt);
        ArrayNode messages = mapper.createArrayNode().add(sysMsg).add(userMsg);

        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        body.set("messages", messages);
        body.put("stream", true);
        body.putObject("options").put("num_ctx", 8192).put("num_predict", 2048);

        log.info("OllamaStream → {} model={} promptLen={}", url, model, prompt.length());
        log.debug("OllamaStream prompt:\n{}", prompt);
        long start = System.currentTimeMillis();

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10)).build();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url + "/api/chat"))
                .header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(timeout))
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                .build();

        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        if (response.statusCode() != 200)
            throw new IllegalStateException("Ollama returned HTTP " + response.statusCode());

        int tokenCount = 0;
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(response.body(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                try {
                    JsonNode chunk = mapper.readTree(line);
                    boolean done  = chunk.path("done").asBoolean(false);
                    String  text  = chunk.path("message").path("content").asText("");
                    if (!done && !text.isEmpty()) tokenCount++;
                    handler.handle(text, done);
                } catch (Exception e) {
                    log.warn("OllamaStream: failed to parse chunk: {}", e.getMessage());
                }
            }
        }
        log.info("OllamaStream ← {} tokens in {}ms", tokenCount, System.currentTimeMillis() - start);
        return tokenCount;
    }

    /** Parses a timeout string like {@code "180s"} to seconds; returns {@code fallback} on failure. */
    private static long parseTimeoutSecs(String value, long fallback) {
        if (value != null && value.endsWith("s")) {
            try { return Long.parseLong(value.substring(0, value.length() - 1)); }
            catch (NumberFormatException ignored) {}
        }
        return fallback;
    }
}
