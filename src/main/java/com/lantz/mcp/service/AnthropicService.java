package com.lantz.mcp.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.utils.AnthropicUtils;
import com.lantz.mcp.utils.FormatAdapter;
import com.lantz.mcp.config.LocalConfig;
import com.lantz.mcp.utils.OllamaUtils;
import com.lantz.mcp.memory.SessionIdExtractor;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Business logic for the Anthropic Messages API wire format.
 *
 * Handles streaming and non-streaming responses, MCP tool_use detection and
 * deduplication, tool-result narration, and all Anthropic SSE formatting.
 * {@link com.lantz.mcp.controller.AnthropicController} is a thin delegate
 * that maps the endpoint and calls {@link #handleMessages}.
 */
@Service
public class AnthropicService {

    private static final Logger log = LoggerFactory.getLogger(AnthropicService.class);

    private final DispatchService     dispatch;
    private final FormatAdapter       adapter;
    private final SessionIdExtractor  sessionIdExtractor;
    private final AnthropicUtils      utils;
    private final OllamaUtils         ollamaUtils;
    private final LocalConfig          localConfig;
    private final ObjectMapper        mapper = new ObjectMapper();

    /**
     * Tracks recently-emitted tool_use blocks to deduplicate concurrent requests.
     *
     * <p>Claude Code routinely sends two parallel /v1/messages requests for the same
     * prompt. Both must return the <em>same</em> {@code tool_use} block with the
     * <em>same</em> {@code tool_id}. Claude Code deduplicates by {@code tool_id} and
     * only calls the MCP server once. A different {@code stop_reason} on the duplicate
     * would suppress the tool call entirely.</p>
     *
     * <p>Key: {@code sessionId + ":" + toolName}.<br>
     * Value: a {@link PendingToolUse} carrying the timestamp and the {@code tool_id}
     * emitted to the first request. Entries older than {@link #TOOL_USE_DEDUP_WINDOW_MS}
     * are evicted lazily.</p>
     */
    private record PendingToolUse(long timestamp, String toolId) {}
    private final java.util.concurrent.ConcurrentHashMap<String, PendingToolUse> recentToolUses =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final long TOOL_USE_DEDUP_WINDOW_MS = 30_000;

    public AnthropicService(DispatchService dispatch, OllamaUtils ollamaUtils, LocalConfig localConfig,
                             FormatAdapter adapter,
                             SessionIdExtractor sessionIdExtractor,
                             AnthropicUtils utils) {
        this.dispatch           = dispatch;
        this.adapter            = adapter;
        this.sessionIdExtractor = sessionIdExtractor;
        this.utils              = utils;
        this.ollamaUtils        = ollamaUtils;
        this.localConfig        = localConfig;
    }

    // ── Entry point ───────────────────────────────────────────────────────────

    public Object handleMessages(JsonNode body, HttpServletRequest req) {
        String model     = adapter.extractModel(body);
        String apiKey    = req.getHeader("x-api-key");
        String sessionId = sessionIdExtractor.extract(req, null, apiKey);
        boolean stream   = body.path("stream").asBoolean(false);

        // ── tool_result follow-up ─────────────────────────────────────────────
        String toolResult = utils.extractToolResultText(body);
        if (toolResult != null) {
            String toolUseId = extractToolUseId(body);
            if (toolUseId != null) {
                String resultDedupKey = sessionId + ":result:" + toolUseId;
                long   now = System.currentTimeMillis();
                PendingToolUse existing = recentToolUses.get(resultDedupKey);
                if (existing != null && now - existing.timestamp() < TOOL_USE_DEDUP_WINDOW_MS) {
                    log.info("AnthropicService: dedup — suppressing duplicate tool_result for id={}", toolUseId);
                    return sseEmitter(out -> emitEmptyMessage(msgId(), display(model), out));
                }
                recentToolUses.put(resultDedupKey, new PendingToolUse(now, toolUseId));
            }

            String originalQuestion = extractMostRecentUserQuestion(body);
            if (originalQuestion != null) {
                String stripped = originalQuestion.replaceFirst("(?i)^Use [\\w_]+:\\s*", "").strip();
                if (!stripped.isEmpty()) originalQuestion = stripped;
            }
            String narrationPrompt = buildNarrationPrompt(originalQuestion, toolResult);
            log.info("AnthropicService: received tool_result — narrating via ollamaStream");
            String sid = sid(sessionId);
            if (stream) return sseEmitter(out -> streamNarration(narrationPrompt, model, sid, out));
            return ResponseEntity.ok(adapter.wrapAnthropic(
                    dispatch.dispatch(narrationPrompt, model, sid), model));
        }

        // ── Normal prompt ─────────────────────────────────────────────────────
        String rawPrompt = adapter.extractPrompt(body, FormatAdapter.Format.ANTHROPIC);
        String slashTool = utils.extractSlashCommandTool(rawPrompt);
        String slashArgs = null;
        if (slashTool != null) {
            slashArgs = utils.extractSlashCommandArgs(rawPrompt);
            if (slashArgs == null)
                slashArgs = utils.extractInlineSlashCommandArgs(rawPrompt);
        }
        String prompt = (slashArgs != null)
                ? slashArgs
                : utils.stripSystemReminders(rawPrompt);

        if (stream) {
            String sid = sid(sessionId);
            return sseEmitter(out -> streamOllamaToAnthropicSse(prompt, slashTool, model, sid, out));
        }

        return ResponseEntity.ok(adapter.wrapAnthropic(
                dispatch.dispatch(prompt, model, sessionId), model));
    }

    // ── Streaming — from Ollama ───────────────────────────────────────────────

    /**
     * @param slashTool bare tool name from a {@code <command-name>} tag, or {@code null}
     *                  for natural-language prompts. When non-null, keyword detection is
     *                  bypassed and this tool is used directly.
     */
    private void streamOllamaToAnthropicSse(String prompt, String slashTool, String modelHint,
                                              String sessionId, SseEmitter emitter) throws Exception {
        String msgId   = msgId();
        String display = display(modelHint);

        String matchedTool = (slashTool != null) ? slashTool : dispatch.findMcpTool(prompt);
        if (matchedTool != null) {
            String         dedupKey = sessionId + ":" + matchedTool;
            long           now      = System.currentTimeMillis();
            PendingToolUse pending  = recentToolUses.get(dedupKey);

            String toolId;
            if (pending != null && now - pending.timestamp() < TOOL_USE_DEDUP_WINDOW_MS) {
                toolId = pending.toolId();
                log.info("AnthropicService: dedup — replaying tool_use '{}' id={} for session={}",
                        matchedTool, toolId, sessionId);
            } else {
                toolId = "toolu_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
                recentToolUses.put(dedupKey, new PendingToolUse(now, toolId));
                recentToolUses.entrySet().removeIf(e -> now - e.getValue().timestamp() > TOOL_USE_DEDUP_WINDOW_MS);
            }

            log.info("AnthropicService: tool='{}' id={} emitting tool_use SSE", matchedTool, toolId);
            emitMessageStart(msgId, display, emitter);
            emitToolUse(toolId, matchedTool, prompt, emitter);
            return;
        }

        emitMessageStart(msgId, display, emitter);

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);
        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        int outputTokens = ollamaUtils.ollamaStream(prompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                ObjectNode delta = mapper.createObjectNode()
                        .put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
            }
        });

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", outputTokens);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    // ── Streaming — wrapping a synchronous response ───────────────────────────

    private void writeAnthropicSse(String response, String modelHint,
                                    SseEmitter emitter) throws IOException {
        String msgId   = msgId();
        String display = display(modelHint);

        emitMessageStart(msgId, display, emitter);

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);
        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        ObjectNode delta = mapper.createObjectNode()
                .put("type", "content_block_delta").put("index", 0);
        delta.putObject("delta").put("type", "text_delta").put("text", response);
        emitSse(emitter, "content_block_delta", delta);

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", response.length() / 4);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    // ── tool_use SSE ──────────────────────────────────────────────────────────

    private void emitEmptyMessage(String msgId, String display, SseEmitter emitter) throws IOException {
        emitMessageStart(msgId, display, emitter);
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", 0);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    private void emitMessageStart(String msgId, String display, SseEmitter emitter) throws IOException {
        ObjectNode ms  = mapper.createObjectNode().put("type", "message_start");
        ObjectNode msg = ms.putObject("message");
        msg.put("id", msgId).put("type", "message").put("role", "assistant").put("model", display);
        msg.putNull("stop_reason").putNull("stop_sequence").putArray("content");
        msg.putObject("usage").put("input_tokens", 0).put("output_tokens", 1);
        emitSse(emitter, "message_start", ms);
    }

    private void emitToolUse(String toolId, String toolName, String prompt,
                              SseEmitter emitter) throws IOException {
        ObjectNode toolArgs = dispatch.buildToolArguments(mapper, dispatch.getMcpTools(), toolName, prompt);
        String argsJson;
        try { argsJson = mapper.writeValueAsString(toolArgs); } catch (Exception e) { argsJson = "{}"; }

        String qualifiedName = "mcp__" + localConfig.getServerName() + "__" + toolName;

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        ObjectNode cb = blockStart.putObject("content_block");
        cb.put("type", "tool_use").put("id", toolId).put("name", qualifiedName);
        cb.putObject("input");
        emitSse(emitter, "content_block_start", blockStart);

        ObjectNode delta = mapper.createObjectNode()
                .put("type", "content_block_delta").put("index", 0);
        delta.putObject("delta").put("type", "input_json_delta").put("partial_json", argsJson);
        emitSse(emitter, "content_block_delta", delta);

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));

        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "tool_use").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", 10);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
        log.info("emitToolUse: qualifiedName='{}'", qualifiedName);
    }

    // ── SSE helpers ───────────────────────────────────────────────────────────

    private void emitSse(SseEmitter emitter, String event, ObjectNode data) throws IOException {
        emitter.send(SseEmitter.event()
                .name(event)
                .data(mapper.writeValueAsString(data), MediaType.APPLICATION_JSON));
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

    private static String msgId() {
        return "msg_" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    private static String sid(String sessionId) {
        return (sessionId != null) ? sessionId : UUID.randomUUID().toString();
    }

    // ── Tool-result narration ─────────────────────────────────────────────────

    private void streamNarration(String narrationPrompt, String modelHint,
                                  String sessionId, SseEmitter emitter) throws Exception {
        String msgId   = msgId();
        String display = display(modelHint);

        emitMessageStart(msgId, display, emitter);

        ObjectNode blockStart = mapper.createObjectNode()
                .put("type", "content_block_start").put("index", 0);
        blockStart.putObject("content_block").put("type", "text").put("text", "");
        emitSse(emitter, "content_block_start", blockStart);
        emitSse(emitter, "ping", mapper.createObjectNode().put("type", "ping"));

        int outputTokens = ollamaUtils.ollamaStream(narrationPrompt, (text, done) -> {
            if (!done && !text.isEmpty()) {
                ObjectNode delta = mapper.createObjectNode()
                        .put("type", "content_block_delta").put("index", 0);
                delta.putObject("delta").put("type", "text_delta").put("text", text);
                emitSse(emitter, "content_block_delta", delta);
            }
        });

        emitSse(emitter, "content_block_stop",
                mapper.createObjectNode().put("type", "content_block_stop").put("index", 0));
        ObjectNode msgDelta = mapper.createObjectNode().put("type", "message_delta");
        msgDelta.putObject("delta").put("stop_reason", "end_turn").putNull("stop_sequence");
        msgDelta.putObject("usage").put("output_tokens", outputTokens);
        emitSse(emitter, "message_delta", msgDelta);
        emitSse(emitter, "message_stop", mapper.createObjectNode().put("type", "message_stop"));
    }

    private static String buildNarrationPrompt(String originalQuestion, String toolResult) {
        String question = originalQuestion;

        if (question != null) {
            question = question.replaceFirst("(?i)^/?mcp__[^_\\s]+__\\S+\\s+", "").strip();
            if (question.isEmpty()) question = null;
        }

        if (question != null && !question.isBlank()
                && toolResult != null && toolResult.startsWith("# Weather for")) {
            String lower = question.toLowerCase();
            boolean hasWeatherContext =
                    lower.contains("weather") || lower.contains("forecast")
                    || lower.contains("temperature") || lower.contains("rain")
                    || lower.contains("snow")  || lower.contains("wind")
                    || lower.contains("humid") || lower.contains("climate");
            if (!hasWeatherContext)
                question = "What is the weather in " + question + "?";
        }

        String questionLine = (question != null && !question.isBlank())
                ? "The user asked: " + question + "\n\n"
                : "";
        return questionLine
                + "The following information was retrieved:\n\n"
                + toolResult
                + "\n\nPlease provide a concise, conversational response based on this data.";
    }

    private static String extractToolUseId(JsonNode body) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) return null;
        JsonNode lastMsg = messages.get(messages.size() - 1);
        JsonNode content = lastMsg.path("content");
        if (!content.isArray()) return null;
        for (JsonNode block : content) {
            if ("tool_result".equals(block.path("type").asText())) {
                String id = block.path("tool_use_id").asText("");
                return id.isBlank() ? null : id;
            }
        }
        return null;
    }

    private String extractMostRecentUserQuestion(JsonNode body) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray()) return null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            JsonNode msg = messages.get(i);
            if (!"user".equals(msg.path("role").asText())) continue;
            JsonNode content = msg.path("content");
            if (content.isTextual()) {
                String raw     = content.asText();
                String cmdArgs = utils.extractSlashCommandArgs(raw);
                if (cmdArgs != null) return cmdArgs;
                String stripped = utils.stripSystemReminders(raw);
                if (!stripped.isBlank()) return stripped;
            }
            if (content.isArray()) {
                boolean allToolResults = true;
                for (JsonNode block : content) {
                    if (!"tool_result".equals(block.path("type").asText())) {
                        allToolResults = false;
                        break;
                    }
                }
                if (allToolResults) continue;
                for (JsonNode block : content) {
                    if ("text".equals(block.path("type").asText())) {
                        String t = block.path("text").asText("");
                        if (!t.isBlank()) {
                            String cmdArgs = utils.extractSlashCommandArgs(t);
                            if (cmdArgs != null) return cmdArgs;
                            String stripped = utils.stripSystemReminders(t);
                            if (!stripped.isBlank()) return stripped;
                        }
                    }
                }
            }
        }
        return null;
    }

}
