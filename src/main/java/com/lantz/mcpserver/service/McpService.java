package com.lantz.mcpserver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpToolProvider;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * JSON-RPC 2.0 dispatch logic for the MCP Streamable HTTP transport.
 *
 * <p>Handles all MCP method routing and response envelope construction.
 * {@link com.lantz.mcpserver.controller.McpController} is a thin HTTP entry point that
 * delegates every request here; all protocol logic lives in this class.</p>
 *
 * <p><b>JSON-RPC methods handled</b></p>
 * <ul>
 *   <li>{@code initialize} — protocol handshake; assigns {@code Mcp-Session-Id}</li>
 *   <li>{@code notifications/*} — client notifications (no {@code id} → 202 No Content)</li>
 *   <li>{@code ping} — liveness check</li>
 *   <li>{@code tools/list} — delegates to {@link McpToolProvider#getToolInfo()}</li>
 *   <li>{@code tools/call} — delegates to {@link McpToolProvider#dispatchToolCall};
 *       returns SSE stream with keepalives when the client requests {@code text/event-stream}</li>
 *   <li>{@code prompts/list} — delegates to {@link McpToolProvider#getPromptInfo()}</li>
 *   <li>{@code prompts/get} — delegates to {@link McpToolProvider#getPrompt}</li>
 *   <li>unknown method — JSON-RPC error {@code -32601}</li>
 * </ul>
 */
public class McpService {

    private static final Logger log = LoggerFactory.getLogger(McpService.class);

    /** SSE timeout for long-running tool calls (1 hour). */
    static final long SSE_TIMEOUT_MS = 3_600_000L;

    /** Interval between SSE keepalive comments while a tool is running. */
    static final long KEEPALIVE_SECS = 15L;

    /** Daemon scheduler shared across all SSE tool invocations. */
    private static final ScheduledExecutorService KEEPALIVE_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mcp-keepalive");
                t.setDaemon(true);
                return t;
            });

    private final McpToolProvider tools;
    private final ObjectMapper    mapper = new ObjectMapper();

    /**
     * Creates a service backed by the given tool provider.
     *
     * @param tools the {@link McpToolProvider} whose tools are exposed over the MCP protocol
     */
    public McpService(McpToolProvider tools) {
        this.tools = tools;
    }

    // ── Entry point ───────────────────────────────────────────────────────────

    /**
     * Dispatches a JSON-RPC 2.0 request to the appropriate handler.
     *
     * <p>Notifications (requests without an {@code id} field) return 202 No Content.
     * All other requests are dispatched by method name and return a JSON-RPC result
     * or error envelope.</p>
     *
     * @param body      the JSON-RPC request body
     * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
     * @return a JSON-RPC 2.0 response envelope, or 202 No Content for notifications
     */
    public ResponseEntity<ObjectNode> handleJsonRpc(JsonNode body, String sessionId) {
        String   method = body.path("method").asText("");
        JsonNode idNode = body.path("id");

        log.debug("MCP {} id={} session={}", method, idNode, sessionId);

        // Notifications have no "id" — 202 No Content, no body
        if (idNode.isMissingNode() || idNode.isNull()) {
            return ResponseEntity.accepted().<ObjectNode>build();
        }

        return switch (method) {
            case "initialize"   -> handleInitialize(idNode, body);
            case "ping"         -> success(idNode, mapper.createObjectNode());
            case "tools/list"   -> success(idNode, tools.getToolInfo());
            case "tools/call"   -> handleToolsCall(idNode, body, sessionId);
            case "prompts/list" -> success(idNode, tools.getPromptInfo());
            case "prompts/get"  -> handlePromptsGet(idNode, body);
            default             -> jsonRpcError(idNode, -32601, "Method not found: " + method);
        };
    }

    /**
     * Handles a {@code tools/call} request via a Server-Sent Events stream, writing
     * directly to {@link HttpServletResponse} on the calling thread.
     *
     * <p>Writing directly avoids the SseEmitter async-context race where events fired
     * immediately after the emitter is returned (e.g. per-chunk headings) are silently
     * dropped because Spring hasn't committed the response headers yet.</p>
     *
     * <p>Keepalive comments are sent from a background scheduler thread; progress
     * notifications and the final result are written from the calling thread, so
     * the {@link com.lantz.protocol.interfaces.ProgressContext} ThreadLocal is visible
     * throughout the tool call.</p>
     *
     * @param body      the full JSON-RPC request body (must have {@code method: "tools/call"})
     * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
     * @param httpResp  the HTTP response to write the SSE stream into
     */
    public void handleToolsCallSse(JsonNode body, String sessionId, HttpServletResponse httpResp)
            throws IOException {
        JsonNode id     = body.path("id");
        JsonNode params = body.path("params");
        String   tool   = params.path("name").asText("");

        JsonNode tokenNode     = params.path("_meta").path("progressToken");
        String   progressToken = (tokenNode.isMissingNode() || tokenNode.isNull())
                ? UUID.randomUUID().toString() : tokenNode.asText();

        log.info("MCP tools/call (SSE) tool='{}' session={}", tool, sessionId);

        httpResp.setContentType("text/event-stream");
        httpResp.setCharacterEncoding("UTF-8");
        httpResp.setHeader("Cache-Control", "no-cache");
        httpResp.setHeader("X-Accel-Buffering", "no");

        PrintWriter writer = httpResp.getWriter();

        // Flush headers immediately so the client sees the SSE stream start
        // before any data events arrive.
        writer.write(": stream-start\n\n");
        writer.flush();

        ScheduledFuture<?> ping = KEEPALIVE_SCHEDULER.scheduleAtFixedRate(() -> {
            synchronized (writer) {
                writer.write(": keepalive\n\n");
                writer.flush();
            }
        }, KEEPALIVE_SECS, KEEPALIVE_SECS, TimeUnit.SECONDS);

        tools.onToolCallProgress(msg -> sendProgress(writer, progressToken, msg));
        try {
            ObjectNode toolResult = executeToolCall(params, sessionId);
            ObjectNode response   = jsonRpcResult(id, toolResult);
            synchronized (writer) {
                writer.write("data: " + mapper.writeValueAsString(response) + "\n\n");
                writer.flush();
            }
        } finally {
            tools.onToolCallProgress(null);
            ping.cancel(false);
        }
    }

    /**
     * Emits a single MCP {@code notifications/progress} event directly to the writer.
     * Errors are swallowed — a disconnected client should not abort the tool.
     */
    private void sendProgress(PrintWriter writer, String progressToken, String message) {
        try {
            ObjectNode params = mapper.createObjectNode();
            params.put("progressToken", progressToken);
            params.put("progress", 0);
            params.put("message", message);
            ObjectNode notification = mapper.createObjectNode();
            notification.put("jsonrpc", "2.0");
            notification.put("method", "notifications/progress");
            notification.set("params", params);
            synchronized (writer) {
                writer.write("data: " + mapper.writeValueAsString(notification) + "\n\n");
                writer.flush();
            }
        } catch (Exception ignored) {}
    }

    // ── JSON-RPC method handlers ──────────────────────────────────────────────

    private ResponseEntity<ObjectNode> handleInitialize(JsonNode id, JsonNode body) {
        String clientName = body.path("params").path("clientInfo").path("name").asText("unknown");
        log.info("MCP initialize — client='{}' protocolVersion='{}'",
                clientName, body.path("params").path("protocolVersion").asText(McpToolProvider.PROTOCOL_VERSION));

        HttpHeaders headers = new HttpHeaders();
        headers.set("Mcp-Session-Id", UUID.randomUUID().toString());

        return ResponseEntity.ok().headers(headers).body(jsonRpcResult(id, tools.buildInitializeResult(body)));
    }

    private ResponseEntity<ObjectNode> handlePromptsGet(JsonNode id, JsonNode body) {
        JsonNode params = body.path("params");
        String   name   = params.path("name").asText("");
        JsonNode args   = params.path("arguments");
        try {
            return success(id, tools.getPrompt(name, args));
        } catch (IllegalArgumentException e) {
            return jsonRpcError(id, -32602, e.getMessage());
        }
    }

    private ResponseEntity<ObjectNode> handleToolsCall(JsonNode id, JsonNode body, String sessionId) {
        return success(id, executeToolCall(body.path("params"), sessionId));
    }

    /**
     * Executes a {@code tools/call} dispatch and returns the content/isError result node.
     * Shared by the synchronous and SSE paths.
     */
    private ObjectNode executeToolCall(JsonNode params, String sessionId) {
        String   toolName  = params.path("name").asText("");
        JsonNode arguments = params.path("arguments");
        String   memoryKey = (sessionId != null && !sessionId.isBlank())
                ? "mcp:" + sessionId : "mcp:" + UUID.randomUUID();

        ArrayNode content;
        boolean   isError = false;
        try {
            content = tools.dispatchToolCall(toolName, arguments, memoryKey);
        } catch (Exception e) {
            log.error("MCP tool '{}' threw: {}", toolName, e.getMessage(), e);
            content = mapper.createArrayNode().add(
                    mapper.createObjectNode().put("type", "text")
                            .put("text", "Tool execution failed: " + e.getMessage()));
            isError = true;
        }

        ObjectNode result = mapper.createObjectNode();
        result.set("content", content);
        result.put("isError", isError);
        return result;
    }

    // ── JSON-RPC envelope helpers ─────────────────────────────────────────────

    private ResponseEntity<ObjectNode> success(JsonNode id, ObjectNode result) {
        return ResponseEntity.ok(jsonRpcResult(id, result));
    }

    ObjectNode jsonRpcResult(JsonNode id, ObjectNode result) {
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id",     id);
        response.set("result", result);
        return response;
    }

    private ResponseEntity<ObjectNode> jsonRpcError(JsonNode id, int code, String message) {
        ObjectNode error = mapper.createObjectNode();
        error.put("code",    code);
        error.put("message", message);
        ObjectNode response = mapper.createObjectNode();
        response.put("jsonrpc", "2.0");
        response.set("id",    id);
        response.set("error", error);
        return ResponseEntity.ok(response);
    }
}
