package com.lantz.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.config.LocalConfig;
import com.lantz.mcp.utils.AnthropicUtils;
import com.lantz.mcp.utils.FormatAdapter;
import com.lantz.mcp.utils.OllamaUtils;
import com.lantz.mcp.memory.SessionIdExtractor;
import com.lantz.mcp.tools.McpToolProvider;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.UUID;

/**
 * Business logic for the Ollama API wire format.
 *
 * Handles {@code POST /ollama/api/chat} and {@code GET /ollama/api/tags}.
 * {@link com.lantz.airouter.controller.OllamaController} is a thin delegate.
 */
@Service
public class OllamaService {

    private final DispatchService    dispatch;
    private final FormatAdapter      adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final LocalConfig        localConfig;
    private final OllamaUtils        ollamaUtils;
    private final McpToolProvider    mcpTools;
    private final AnthropicUtils     anthropicUtils;
    private final ObjectMapper       mapper = new ObjectMapper();

    public OllamaService(DispatchService dispatch,
                          FormatAdapter adapter,
                          SessionIdExtractor sessionIdExtractor,
                          LocalConfig localConfig,
                          OllamaUtils ollamaUtils,
                          McpToolProvider mcpTools,
                          AnthropicUtils anthropicUtils) {
        this.dispatch        = dispatch;
        this.adapter         = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
        this.localConfig     = localConfig;
        this.ollamaUtils     = ollamaUtils;
        this.mcpTools        = mcpTools;
        this.anthropicUtils  = anthropicUtils;
    }

    // ── Entry points ──────────────────────────────────────────────────────────

    public Object handleChat(JsonNode body, HttpServletRequest req,
                              jakarta.servlet.http.HttpServletResponse res) {
        String  prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OLLAMA);
        String  model     = adapter.extractModel(body);
        String  convId    = adapter.extractConversationId(body);
        String  sessionId = sessionIdExtractor.extract(req, convId, null);
        boolean stream    = body.path("stream").asBoolean(false);

        // Always respond as NDJSON — the CLI sends Accept: application/x-ndjson regardless of stream flag.
        res.setContentType("application/x-ndjson");

        // ── MCP tool detection ────────────────────────────────────────────────
        String toolName = mcpTools.findMcpTool(prompt);
        if (toolName != null) {
            return (StreamingResponseBody) out -> {
                try {
                    ObjectNode args = dispatch.buildToolArguments(mapper, mcpTools, toolName, prompt);

                    // Run the tool in a background thread so the streaming thread can
                    // send keepalive pings every 10 s while waiting.  This prevents the
                    // Ollama CLI from closing the connection during long operations
                    // (e.g. image generation which can take 60–90 s).
                    java.util.concurrent.CompletableFuture<ArrayNode>
                            future = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try { return mcpTools.dispatchToolCall(toolName, args, sessionId); }
                        catch (Exception e) { throw new RuntimeException(e); }
                    });

                    future.join(); // wait for tool completion

                    String toolText = anthropicUtils.extractTextFromToolResult(future.get());

                    if (toolText.contains("Image generated successfully")) {
                        // Extract and display the URL directly — do not narrate, since
                        // qwen2.5:7b has no way to see the image and will hallucinate a description.
                        String url = "";
                        for (String line : toolText.split("\n")) {
                            if (line.startsWith("URL:")) { url = line.substring(4).strip(); break; }
                        }
                        String display = url.isBlank()
                                ? toolText
                                : "Image generated successfully.\nView it at: " + url;
                        ObjectNode msg   = mapper.createObjectNode()
                                .put("role", "assistant").put("content", display);
                        ObjectNode chunk = mapper.createObjectNode()
                                .put("model", model).put("created_at", Instant.now().toString())
                                .put("done", false);
                        chunk.set("message", msg);
                        out.write((mapper.writeValueAsString(chunk) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    } else {
                        String narration = "The following information was retrieved:\n\n"
                                + toolText
                                + "\n\nPlease provide a concise, conversational response based on this data.";
                        ollamaUtils.ollamaStream(narration, (text, done) -> {
                            if (!done && !text.isEmpty()) {
                                ObjectNode msg   = mapper.createObjectNode()
                                        .put("role", "assistant").put("content", text);
                                ObjectNode chunk = mapper.createObjectNode()
                                        .put("model", model).put("created_at", Instant.now().toString())
                                        .put("done", false);
                                chunk.set("message", msg);
                                out.write((mapper.writeValueAsString(chunk) + "\n")
                                        .getBytes(StandardCharsets.UTF_8));
                                out.flush();
                            }
                        });
                    }
                } catch (Exception e) {
                    // best-effort; fall through to done marker
                }
                ObjectNode doneMsg = mapper.createObjectNode().put("role","assistant").put("content","");
                ObjectNode done    = mapper.createObjectNode()
                        .put("model", model).put("created_at", Instant.now().toString())
                        .put("done", true).put("done_reason", "stop");
                done.set("message", doneMsg);
                out.write((mapper.writeValueAsString(done) + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            };
        }

        if (!stream) {
            // Non-streaming: single NDJSON line with the complete response and done:true
            return (StreamingResponseBody) out -> {
                String response = dispatch.dispatch(prompt, model, sessionId);
                ObjectNode msg  = mapper.createObjectNode()
                        .put("role", "assistant").put("content", response);
                ObjectNode done = mapper.createObjectNode()
                        .put("model",       model)
                        .put("created_at",  Instant.now().toString())
                        .put("done",        true)
                        .put("done_reason", "stop");
                done.set("message", msg);
                out.write((mapper.writeValueAsString(done) + "\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            };
        }

        // Streaming: NDJSON — each chunk is {"message":{"role":"assistant","content":"..."},"done":false}
        res.setContentType("application/x-ndjson");
        return (StreamingResponseBody) out -> {
            try {
                ollamaUtils.ollamaStream(prompt, (text, done) -> {
                    if (!done && !text.isEmpty()) {
                        ObjectNode message = mapper.createObjectNode()
                                .put("role", "assistant").put("content", text);
                        ObjectNode chunk = mapper.createObjectNode()
                                .put("model",      model)
                                .put("created_at", Instant.now().toString())
                                .put("done",       false);
                        chunk.set("message", message);
                        out.write((mapper.writeValueAsString(chunk) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });
            } catch (Exception e) {
                // best-effort; fall through to done marker
            }
            ObjectNode doneMsg = mapper.createObjectNode()
                    .put("role", "assistant").put("content", "");
            ObjectNode done = mapper.createObjectNode()
                    .put("model",       model)
                    .put("created_at",  Instant.now().toString())
                    .put("done",        true)
                    .put("done_reason", "stop");
            done.set("message", doneMsg);
            out.write((mapper.writeValueAsString(done) + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        };
    }

    /** Returns an empty user object for {@code POST /api/me} (auth endpoint used by interactive mode). */
    public ResponseEntity<ObjectNode> handleMe() {
        return ResponseEntity.ok(mapper.createObjectNode());
    }

    /**
     * Handles {@code POST /api/generate} — the Ollama text-generation endpoint used by
     * the CLI chat mode.  Returns NDJSON (one JSON object per line) when streaming.
     * Each chunk is {@code {"model":"...","created_at":"...","response":"...","done":false}},
     * with a final line where {@code "done": true}.
     */
    public Object handleGenerate(JsonNode body, jakarta.servlet.http.HttpServletResponse res) {
        String  model  = body.path("model").asText("");
        String  prompt = body.path("prompt").asText("");
        boolean stream = body.path("stream").asBoolean(true);
        String  sid    = UUID.randomUUID().toString();

        if (!stream) {
            String response = dispatch.dispatch(prompt, model, sid);
            ObjectNode result = mapper.createObjectNode()
                    .put("model",       model)
                    .put("created_at",  Instant.now().toString())
                    .put("response",    response)
                    .put("done",        true)
                    .put("done_reason", "stop");
            return ResponseEntity.ok(result);
        }

        // Return StreamingResponseBody directly (not wrapped in ResponseEntity) so Spring's
        // StreamingResponseBodyReturnValueHandler picks it up; set Content-Type on the response.
        res.setContentType("application/x-ndjson");
        return (StreamingResponseBody) out -> {
            try {
                ollamaUtils.ollamaStream(prompt, (text, done) -> {
                    if (!done && !text.isEmpty()) {
                        ObjectNode chunk = mapper.createObjectNode()
                                .put("model",      model)
                                .put("created_at", Instant.now().toString())
                                .put("response",   text)
                                .put("done",       false);
                        out.write((mapper.writeValueAsString(chunk) + "\n")
                                .getBytes(StandardCharsets.UTF_8));
                        out.flush();
                    }
                });
            } catch (Exception e) {
                // best-effort; fall through to done marker
            }
            ObjectNode done = mapper.createObjectNode()
                    .put("model",       model)
                    .put("created_at",  Instant.now().toString())
                    .put("response",    "")
                    .put("done",        true)
                    .put("done_reason", "stop");
            out.write((mapper.writeValueAsString(done) + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        };
    }

    public ResponseEntity<ObjectNode> handleVersion() {
        return ResponseEntity.ok(mapper.createObjectNode().put("version", "0.0.1"));
    }

    /** Returns an empty running-model list for {@code GET /api/ps}. */
    public ResponseEntity<ObjectNode> handlePs() {
        ObjectNode root = mapper.createObjectNode();
        root.putArray("models");
        return ResponseEntity.ok(root);
    }

    /**
     * Returns minimal model metadata for {@code POST /api/show}.
     * The Ollama CLI calls this for each model during {@code ollama list}
     * to populate size, digest, and details fields.
     */
    public ResponseEntity<ObjectNode> handleShow(JsonNode body) {
        ObjectNode details = mapper.createObjectNode()
                .put("parent_model",       "")
                .put("format",             "")
                .put("family",             "")
                .put("parameter_size",     "")
                .put("quantization_level", "");
        details.putArray("families");

        ObjectNode root = mapper.createObjectNode()
                .put("license",    "")
                .put("modelfile",  "")
                .put("parameters", "")
                .put("template",   "");
        root.set("details", details);
        return ResponseEntity.ok(root);
    }

    public ResponseEntity<ObjectNode> handleModelTags() {
        ObjectNode root   = mapper.createObjectNode();
        ArrayNode  models = mapper.createArrayNode();
        String now = Instant.now().toString();
        for (String[] entry : localConfig.getModelsList()) {
            ObjectNode details = mapper.createObjectNode()
                    .put("parent_model",       "")
                    .put("format",             "")
                    .put("family",             "")
                    .put("parameter_size",     "")
                    .put("quantization_level", "");
            details.putArray("families");   // empty array, not null

            // digest must be ≥ 12 chars — the CLI slices [:12] for display and panics on "".
            // Use a deterministic placeholder (64 zeros, SHA256-length) for routing aliases
            // that don't correspond to actual Ollama model files.
            ObjectNode model = mapper.createObjectNode();
            model.put("name",        entry[0])
                 .put("model",       entry[0])
                 .put("modified_at", now)
                 .put("size",        0L)
                 .put("digest",      "0".repeat(64));
            model.set("details", details);
            models.add(model);
        }
        root.set("models", models);
        return ResponseEntity.ok(root);
    }
}
