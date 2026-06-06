package com.lantz.mcpserver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;

import java.util.UUID;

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
 *   <li>{@code tools/call} — delegates to {@link McpToolProvider#dispatchToolCall}</li>
 *   <li>{@code prompts/list} — delegates to {@link McpToolProvider#getPromptInfo()}</li>
 *   <li>{@code prompts/get} — delegates to {@link McpToolProvider#getPrompt}</li>
 *   <li>unknown method — JSON-RPC error {@code -32601}</li>
 * </ul>
 */
public class McpService {

    private static final Logger log = LoggerFactory.getLogger(McpService.class);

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
        JsonNode params    = body.path("params");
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
        return success(id, result);
    }

    // ── JSON-RPC envelope helpers ─────────────────────────────────────────────

    private ResponseEntity<ObjectNode> success(JsonNode id, ObjectNode result) {
        return ResponseEntity.ok(jsonRpcResult(id, result));
    }

    private ObjectNode jsonRpcResult(JsonNode id, ObjectNode result) {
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
