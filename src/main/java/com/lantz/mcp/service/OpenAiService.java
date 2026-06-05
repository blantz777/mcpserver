package com.lantz.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.config.LocalConfig;
import com.lantz.mcp.utils.FormatAdapter;
import com.lantz.mcp.utils.OllamaUtils;
import com.lantz.mcp.memory.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Business logic for the OpenAI Chat Completions wire format.
 *
 * Handles {@code POST /v1/chat/completions} (streaming and non-streaming) and
 * {@code GET /v1/models}.
 * {@link com.lantz.mcp.controller.OpenAiController} is a thin delegate.
 */
@Service
public class OpenAiService {

    private final DispatchService    dispatch;
    private final FormatAdapter      adapter;
    private final SessionIdExtractor sessionIdExtractor;
    private final OllamaUtils         ollamaUtils;
    private final LocalConfig          localConfig;
    private final ObjectMapper       mapper = new ObjectMapper();

    public OpenAiService(DispatchService dispatch, OllamaUtils ollamaUtils, LocalConfig localConfig,
                          FormatAdapter adapter,
                          SessionIdExtractor sessionIdExtractor) {
        this.dispatch           = dispatch;
        this.adapter            = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
        this.ollamaUtils        = ollamaUtils;
        this.localConfig        = localConfig;
    }

    // ── Entry points ──────────────────────────────────────────────────────────

    public Object handleChatCompletions(JsonNode body, HttpServletRequest req) {
        String prompt    = adapter.extractPrompt(body, FormatAdapter.Format.OPENAI);
        String model     = adapter.extractModel(body);
        String convId    = adapter.extractConversationId(body);
        String apiKey    = req.getHeader("Authorization");
        String sessionId = sessionIdExtractor.extract(req, convId, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        if (stream) {
            return sseEmitter(emitter -> streamOllamaToOpenAiSse(prompt, model, emitter));
        }

        return ResponseEntity.ok(adapter.wrapOpenAi(
                dispatch.dispatch(prompt, model, sessionId), model));
    }

    public ResponseEntity<ObjectNode> handleListModels() {
        return ResponseEntity.ok(adapter.buildModelsList());
    }

    // ── Streaming — from Ollama ───────────────────────────────────────────────

    private void streamOllamaToOpenAiSse(String prompt, String modelHint,
                                          SseEmitter emitter) throws Exception {
        String chatId  = chatId();
        String display = display(modelHint);
        long created   = Instant.now().getEpochSecond();

        emitChunk(emitter, chatId, display, created, "assistant", "", null);

        ollamaUtils.ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty())
                emitChunk(emitter, chatId, display, created, null, text, null);
        });

        emitChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    // ── Streaming — wrapping a synchronous response ───────────────────────────

    private void writeOpenAiSse(String response, String modelHint,
                                  SseEmitter emitter) throws IOException {
        String chatId  = chatId();
        String display = display(modelHint);
        long created   = Instant.now().getEpochSecond();

        emitChunk(emitter, chatId, display, created, "assistant", "", null);
        emitChunk(emitter, chatId, display, created, null, response, null);
        emitChunk(emitter, chatId, display, created, null, "", "stop");
        emitter.send(SseEmitter.event().data("[DONE]"));
    }

    // ── SSE helpers ───────────────────────────────────────────────────────────

    private void emitChunk(SseEmitter emitter, String id, String model, long created,
                            String role, String content, String finishReason) throws IOException {
        ObjectNode delta = mapper.createObjectNode();
        if (role    != null) delta.put("role",    role);
        if (content != null) delta.put("content", content);

        ObjectNode choice = mapper.createObjectNode().put("index", 0);
        choice.set("delta", delta);
        if (finishReason != null) choice.put("finish_reason", finishReason);
        else choice.putNull("finish_reason");

        ObjectNode chunk = mapper.createObjectNode()
                .put("id", id).put("object", "chat.completion.chunk")
                .put("created", created).put("model", model);
        chunk.putArray("choices").add(choice);

        emitter.send(SseEmitter.event()
                .data(mapper.writeValueAsString(chunk), MediaType.APPLICATION_JSON));
    }

    private SseEmitter sseEmitter(SseTask task) {
        SseEmitter emitter = new SseEmitter(localConfig.getDefaultModelTimeoutMs());
        CompletableFuture.runAsync(() -> {
            try { task.run(emitter); emitter.complete(); }
            catch (Exception e) { emitter.completeWithError(e); }
        });
        return emitter;
    }

    @FunctionalInterface
    private interface SseTask { void run(SseEmitter emitter) throws Exception; }

    private String display(String modelHint) {
        return (modelHint != null && !modelHint.isBlank()) ? modelHint : localConfig.getDefaultModelName();
    }

    private static String chatId() {
        return "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    private static String sid(String sessionId) {
        return (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    }
}
