package com.lantz.mcpserver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpToolProvider;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.PrintWriter;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

/**
 * JSON-RPC 2.0 dispatch logic for the MCP Streamable HTTP transport.
 *
 * <p>Handles all MCP method routing and response envelope construction. {@link
 * com.lantz.mcpserver.controller.McpController} is a thin HTTP entry point that delegates every
 * request here; all protocol logic lives in this class.
 *
 * <p><b>JSON-RPC methods handled</b>
 *
 * <ul>
 *   <li>{@code initialize} — protocol handshake; assigns {@code Mcp-Session-Id}
 *   <li>{@code notifications/*} — client notifications (no {@code id} → 202 No Content)
 *   <li>{@code ping} — liveness check
 *   <li>{@code tools/list} — delegates to {@link McpToolProvider#getToolInfo()}
 *   <li>{@code tools/call} — delegates to {@link McpToolProvider#dispatchToolCall}; returns SSE
 *       stream with keepalives when the client requests {@code text/event-stream}
 *   <li>{@code prompts/list} — delegates to {@link McpToolProvider#getPromptInfo()}
 *   <li>{@code prompts/get} — delegates to {@link McpToolProvider#getPrompt}
 *   <li>unknown method — JSON-RPC error {@code -32601}
 * </ul>
 */
public class McpService {

  private static final Logger log = LoggerFactory.getLogger(McpService.class);

  /** Interval between SSE keepalive comments while a tool is running. */
  static final long KEEPALIVE_SECS = 15L;

  /** Daemon scheduler shared across all SSE tool invocations. */
  private static final ScheduledExecutorService KEEPALIVE_SCHEDULER =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            final Thread thread = new Thread(r, "mcp-keepalive");
            thread.setDaemon(true);
            return thread;
          });

  private final McpToolProvider tools;
  private final ObjectMapper mapper = new ObjectMapper();

  /**
   * Creates a service backed by the given tool provider.
   *
   * @param tools the {@link McpToolProvider} whose tools are exposed over the MCP protocol
   */
  public McpService(final McpToolProvider tools) {
    this.tools = tools;
  }

  // ── Entry point ───────────────────────────────────────────────────────────

  /**
   * Dispatches a JSON-RPC 2.0 request to the appropriate handler.
   *
   * <p>Notifications (requests without an {@code id} field) return 202 No Content. All other
   * requests are dispatched by method name and return a JSON-RPC result or error envelope.
   *
   * @param body the JSON-RPC request body
   * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
   * @return a JSON-RPC 2.0 response envelope, or 202 No Content for notifications
   */
  public ResponseEntity<ObjectNode> handleJsonRpc(final JsonNode body, final String sessionId) {
    final String method = body.path("method").asText("");
    final JsonNode idNode = body.path("id");

    log.debug("MCP {} id={} session={}", method, idNode, sessionId);

    // Notifications have no "id" — 202 No Content, no body
    final ResponseEntity<ObjectNode> response;
    if (idNode.isMissingNode() || idNode.isNull()) {
      response = ResponseEntity.accepted().build();
    } else {
      response =
          switch (method) {
            case "initialize" -> handleInitialize(idNode, body);
            case "ping" -> success(idNode, mapper.createObjectNode());
            case "tools/list" -> success(idNode, tools.getToolInfo());
            case "tools/call" -> handleToolsCall(idNode, body, sessionId);
            case "prompts/list" -> success(idNode, tools.getPromptInfo());
            case "prompts/get" -> handlePromptsGet(idNode, body);
            default -> jsonRpcError(idNode, -32601, "Method not found: " + method);
          };
    }
    return response;
  }

  /**
   * Handles a {@code tools/call} request via a Server-Sent Events stream, writing directly to
   * {@link HttpServletResponse} on the calling thread.
   *
   * <p>Writing directly avoids the SseEmitter async-context race where events fired immediately
   * after the emitter is returned (e.g. per-chunk headings) are silently dropped because Spring
   * hasn't committed the response headers yet.
   *
   * <p>Keepalive comments are sent from a background scheduler thread; progress notifications and
   * the final result are written from the calling thread, so any thread-local progress context
   * installed by the tool provider remains visible throughout the tool call.
   *
   * @param body the full JSON-RPC request body (must have {@code method: "tools/call"})
   * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
   * @param httpResp the HTTP response to write the SSE stream into
   * @throws IOException if writing the SSE stream to the response fails
   */
  public void handleToolsCallSse(
      final JsonNode body, final String sessionId, final HttpServletResponse httpResp)
      throws IOException {
    final JsonNode idNode = body.path("id");
    final JsonNode params = body.path("params");
    final String tool = params.path("name").asText("");

    final JsonNode tokenNode = params.path("_meta").path("progressToken");
    final String progressToken =
        (tokenNode.isMissingNode() || tokenNode.isNull())
            ? UUID.randomUUID().toString()
            : tokenNode.asText();

    log.info("MCP tools/call (SSE) tool='{}' session={}", tool, sessionId);

    httpResp.setContentType("text/event-stream");
    httpResp.setCharacterEncoding("UTF-8");
    httpResp.setHeader("Cache-Control", "no-cache");
    httpResp.setHeader("X-Accel-Buffering", "no");

    final PrintWriter writer = httpResp.getWriter();
    final Object writeLock = new Object();

    // Flush headers immediately so the client sees the SSE stream start
    // before any data events arrive.
    writer.write(": stream-start\n\n");
    writer.flush();

    final ScheduledFuture<?> ping =
        KEEPALIVE_SCHEDULER.scheduleAtFixedRate(
            () -> {
              synchronized (writeLock) {
                writer.write(": keepalive\n\n");
                writer.flush();
              }
            },
            KEEPALIVE_SECS,
            KEEPALIVE_SECS,
            TimeUnit.SECONDS);

    tools.onToolCallProgress(msg -> sendProgress(writer, writeLock, progressToken, msg));
    try {
      final ObjectNode toolResult = executeToolCall(params, sessionId);
      final ObjectNode response = jsonRpcResult(idNode, toolResult);
      synchronized (writeLock) {
        writer.write("data: " + mapper.writeValueAsString(response) + "\n\n");
        writer.flush();
      }
    } finally {
      tools.onToolCallProgress(null);
      ping.cancel(false);
    }
  }

  /**
   * Emits a single MCP {@code notifications/progress} event directly to the writer. Errors are
   * swallowed — a disconnected client should not abort the tool.
   */
  private void sendProgress(
      final PrintWriter writer,
      final Object writeLock,
      final String progressToken,
      final String message) {
    try {
      final ObjectNode params = mapper.createObjectNode();
      params.put("progressToken", progressToken);
      params.put("progress", 0);
      params.put("message", message);
      final ObjectNode notification = mapper.createObjectNode();
      notification.put("jsonrpc", "2.0");
      notification.put("method", "notifications/progress");
      notification.set("params", params);
      synchronized (writeLock) {
        writer.write("data: " + mapper.writeValueAsString(notification) + "\n\n");
        writer.flush();
      }
    } catch (Exception ignored) {
    }
  }

  // ── JSON-RPC method handlers ──────────────────────────────────────────────

  private ResponseEntity<ObjectNode> handleInitialize(final JsonNode idNode, final JsonNode body) {
    final String clientName = body.path("params").path("clientInfo").path("name").asText("unknown");
    log.info(
        "MCP initialize — client='{}' protocolVersion='{}'",
        clientName,
        body.path("params").path("protocolVersion").asText(McpToolProvider.PROTOCOL_VERSION));

    final HttpHeaders headers = new HttpHeaders();
    headers.set("Mcp-Session-Id", UUID.randomUUID().toString());

    return ResponseEntity.ok()
        .headers(headers)
        .body(jsonRpcResult(idNode, tools.buildInitializeResult(body)));
  }

  private ResponseEntity<ObjectNode> handlePromptsGet(final JsonNode idNode, final JsonNode body) {
    final JsonNode params = body.path("params");
    final String name = params.path("name").asText("");
    final JsonNode args = params.path("arguments");
    ResponseEntity<ObjectNode>
        result; // NOPMD - LocalVariableCouldBeFinal: Java prohibits final on try-catch blank
    // variable
    try {
      result = success(idNode, tools.getPrompt(name, args));
    } catch (IllegalArgumentException e) {
      result = jsonRpcError(idNode, -32602, e.getMessage());
    }
    return result;
  }

  private ResponseEntity<ObjectNode> handleToolsCall(
      final JsonNode idNode, final JsonNode body, final String sessionId) {
    return success(idNode, executeToolCall(body.path("params"), sessionId));
  }

  /**
   * Executes a {@code tools/call} dispatch and returns the content/isError result node. Shared by
   * the synchronous and SSE paths.
   */
  private ObjectNode executeToolCall(final JsonNode params, final String sessionId) {
    final String toolName = params.path("name").asText("");
    final JsonNode arguments = params.path("arguments");
    final String memoryKey =
        (sessionId != null && !sessionId.isBlank())
            ? "mcp:" + sessionId
            : "mcp:" + UUID.randomUUID();

    ArrayNode content = null;
    String errorMessage = null;
    try {
      content = tools.dispatchToolCall(toolName, arguments, memoryKey);
    } catch (Exception e) {
      log.error("MCP tool '{}' threw: {}", toolName, e.getMessage(), e);
      errorMessage = e.getMessage();
    }
    final boolean isError = (errorMessage != null);
    final ArrayNode finalContent =
        (content != null)
            ? content
            : mapper
                .createArrayNode()
                .add(
                    mapper
                        .createObjectNode()
                        .put("type", "text")
                        .put("text", "Tool execution failed: " + errorMessage));

    final ObjectNode result = mapper.createObjectNode();
    result.set("content", finalContent);
    result.put("isError", isError); // NOPMD - isError is effectively final (set once via ternary)
    return result;
  }

  // ── JSON-RPC envelope helpers ─────────────────────────────────────────────

  private ResponseEntity<ObjectNode> success(final JsonNode idNode, final ObjectNode result) {
    return ResponseEntity.ok(jsonRpcResult(idNode, result));
  }

  ObjectNode jsonRpcResult(final JsonNode idNode, final ObjectNode result) {
    final ObjectNode response = mapper.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", idNode);
    response.set("result", result);
    return response;
  }

  private ResponseEntity<ObjectNode> jsonRpcError(
      final JsonNode idNode, final int code, final String message) {
    final ObjectNode error = mapper.createObjectNode();
    error.put("code", code);
    error.put("message", message);
    final ObjectNode response = mapper.createObjectNode();
    response.put("jsonrpc", "2.0");
    response.set("id", idNode);
    response.set("error", error);
    return ResponseEntity.ok(response);
  }
}
