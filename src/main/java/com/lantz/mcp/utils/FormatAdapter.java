package com.lantz.mcp.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.config.LocalConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.UUID;

/**
 * Translates between Anthropic, OpenAI, and Ollama request/response wire formats.
 *
 * All wire-format logic lives here. Deployment-specific configuration
 * (e.g. the model catalogue) is supplied by the injected {@link LocalConfig}.
 *
 * Incoming formats:
 *   POST /v1/chat/completions  — OpenAI
 *   POST /v1/messages          — Anthropic
 *   POST /ollama/api/chat      — Ollama
 */
@Component
public class FormatAdapter {

    @Value("${mcp.server.name:private-cluster}")
    private String serverName;

    private final LocalConfig    localConfig;
    private final ObjectMapper   mapper = new ObjectMapper();

    public FormatAdapter(LocalConfig localConfig) {
        this.localConfig = localConfig;
    }

    public enum Format { OPENAI, ANTHROPIC, OLLAMA }

    // ── Inbound normalisation ─────────────────────────────────────────────────

    /** Extract the last user message from any format as a plain string. */
    public String extractPrompt(JsonNode body, Format format) {
        return switch (format) {
            case OPENAI, OLLAMA -> extractLastUserContent(body.path("messages"));
            case ANTHROPIC -> {
                JsonNode messages = body.path("messages");
                yield extractLastUserContent(messages);
            }
        };
    }

    /** Extract the conversation id (OpenAI format only — used for OpenWebUI session ID). */
    public String extractConversationId(JsonNode body) {
        JsonNode id = body.path("id");
        return id.isMissingNode() ? null : id.asText(null);
    }

    /** Extract the model hint from the request, if present. */
    public String extractModel(JsonNode body) {
        JsonNode model = body.path("model");
        return model.isMissingNode() ? null : model.asText(null);
    }

    // ── Outbound wrapping ─────────────────────────────────────────────────────

    /** Wrap a plain text response in the OpenAI chat completions format. */
    public ObjectNode wrapOpenAi(String responseText, String model) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8));
        root.put("object", "chat.completion");
        root.put("created", System.currentTimeMillis() / 1000);
        root.put("model", model != null ? model : serverName);

        ObjectNode message = mapper.createObjectNode();
        message.put("role", "assistant");
        message.put("content", responseText);

        ObjectNode choice = mapper.createObjectNode();
        choice.put("index", 0);
        choice.set("message", message);
        choice.put("finish_reason", "stop");

        ArrayNode choices = mapper.createArrayNode();
        choices.add(choice);
        root.set("choices", choices);

        ObjectNode usage = mapper.createObjectNode();
        usage.put("prompt_tokens", 0);
        usage.put("completion_tokens", 0);
        usage.put("total_tokens", 0);
        root.set("usage", usage);

        return root;
    }

    /** Wrap a plain text response in the Anthropic messages format. */
    public ObjectNode wrapAnthropic(String responseText, String model) {
        ObjectNode root = mapper.createObjectNode();
        root.put("id", "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24));
        root.put("type", "message");
        root.put("role", "assistant");
        root.put("model", model != null ? model : serverName);
        root.put("stop_reason", "end_turn");
        root.putNull("stop_sequence");

        ObjectNode textBlock = mapper.createObjectNode();
        textBlock.put("type", "text");
        textBlock.put("text", responseText);

        ArrayNode content = mapper.createArrayNode();
        content.add(textBlock);
        root.set("content", content);

        ObjectNode usage = mapper.createObjectNode();
        usage.put("input_tokens", 0);
        usage.put("output_tokens", 0);
        root.set("usage", usage);

        return root;
    }

    /** Wrap a plain text response in the Ollama chat format. */
    public ObjectNode wrapOllama(String responseText, String model) {
        ObjectNode root = mapper.createObjectNode();
        root.put("model", model != null ? model : serverName);
        root.put("created_at", java.time.Instant.now().toString());

        ObjectNode message = mapper.createObjectNode();
        message.put("role", "assistant");
        message.put("content", responseText);
        root.set("message", message);

        root.put("done", true);
        root.put("done_reason", "stop");
        return root;
    }

    // ── /v1/models list ───────────────────────────────────────────────────────

    /**
     * Builds the OpenAI-format {@code GET /v1/models} response using the
     * model entries supplied by the injected {@link LocalConfig}.
     */
    public ObjectNode buildModelsList() {
        ObjectNode root = mapper.createObjectNode();
        root.put("object", "list");
        ArrayNode data = mapper.createArrayNode();
        for (String[] entry : localConfig.getModelsList()) {
            ObjectNode model = mapper.createObjectNode();
            model.put("id",          entry[0]);
            model.put("object",      "model");
            model.put("created",     0);
            model.put("owned_by",    serverName);
            model.put("description", entry[1]);
            data.add(model);
        }
        root.set("data", data);
        return root;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private String extractLastUserContent(JsonNode messages) {
        if (!messages.isArray() || messages.isEmpty()) return "";
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode msg = messages.get(i);
            if ("user".equals(msg.path("role").asText(""))) {
                JsonNode content = msg.path("content");
                if (content.isTextual()) return content.asText();
                if (content.isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode block : content) {
                        if ("text".equals(block.path("type").asText("")))
                            sb.append(block.path("text").asText(""));
                    }
                    return sb.toString();
                }
            }
        }
        return "";
    }
}
