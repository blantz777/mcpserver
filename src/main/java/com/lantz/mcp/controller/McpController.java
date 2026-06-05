package com.lantz.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.tools.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

/**
 * MCP (Model Context Protocol) server — Streamable HTTP transport, protocol layer only.
 *
 * Handles JSON-RPC 2.0 envelope parsing and routing. All tool logic lives in the
 * injected {@link McpToolProvider} (implemented by {@code McpTools}), making this
 * controller reusable in other projects by simply swapping the provider.
 *
 * JSON-RPC methods handled
 * ────────────────────────
 *   initialize       — protocol handshake; assigns Mcp-Session-Id
 *   notifications/*  — client notifications (no id → 202 No Content)
 *   ping             — liveness check
 *   tools/list       — delegates to McpToolProvider.getToolInfo()
 *   tools/call       — delegates to McpToolProvider.dispatchToolCall()
 *
 * Transport
 * ─────────
 *   POST /mcp — all JSON-RPC messages
 *   GET  /mcp — returns 405 (no SSE subsidiary channel; clients use request/response mode)
 *
 * Claude Code settings.json
 * ─────────────────────────
 *   "mcpServers": { "private-cluster": { "url": "http://10.0.1.251:8080/mcp" } }
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);

    private final McpToolProvider tools;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Creates a controller backed by the given tool provider.
     *
     * @param tools the {@link McpToolProvider} whose tools are exposed at {@code POST /mcp}
     */
    public McpController(McpToolProvider tools) {
        this.tools = tools;
    }

    // ── Streamable HTTP entry points ──────────────────────────────────────────

    /**
     * Main JSON-RPC 2.0 entry point for all MCP messages.
     *
     * <p>Notifications (requests without an {@code id} field) return 202 No Content.
     * All other requests are dispatched by method name and return a JSON-RPC result
     * or error envelope.</p>
     *
     * @param body      the JSON-RPC request body
     * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
     * @return a JSON-RPC 2.0 response envelope, or 202 No Content for notifications
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> handleJsonRpc(
            @RequestBody JsonNode body,
            @RequestHeader(value = "Mcp-Session-Id", required = false) String sessionId) {

        String method   = body.path("method").asText("");
        JsonNode idNode = body.path("id");

        log.debug("MCP {} id={} session={}", method, idNode, sessionId);

        // Notifications have no "id" — 202 No Content, no body
        if (idNode.isMissingNode() || idNode.isNull()) {
            return ResponseEntity.accepted().<ObjectNode>build();
        }

        return switch (method) {
            case "initialize"   -> handleInitialize(idNode, body);
            case "ping"         -> success(idNode, mapper.createObjectNode());
            case "tools/list"   -> handleToolsList(idNode);
            case "tools/call"   -> handleToolsCall(idNode, body, sessionId);
            case "prompts/list" -> handlePromptsList(idNode);
            case "prompts/get"  -> handlePromptsGet(idNode, body);
            default             -> jsonRpcError(idNode, -32601, "Method not found: " + method);
        };
    }

    /**
     * Returns HTTP 405 Method Not Allowed for {@code GET /mcp}.
     *
     * <p>A 405 response signals to MCP clients that this server does not support
     * a persistent SSE subsidiary channel; clients should use request/response mode only.</p>
     *
     * @return a 405 response with no body
     */
    @GetMapping
    public ResponseEntity<Void> noSseChannel() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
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

    private ResponseEntity<ObjectNode> handleToolsList(JsonNode id) {
        return success(id, tools.getToolInfo());
    }

    private ResponseEntity<ObjectNode> handlePromptsList(JsonNode id) {
        return success(id, tools.getPromptInfo());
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
        String toolName    = params.path("name").asText("");
        JsonNode arguments = params.path("arguments");
        String memoryKey   = (sessionId != null && !sessionId.isBlank())
                ? "mcp:" + sessionId : "mcp:" + UUID.randomUUID();

        ArrayNode content;
        boolean isError = false;
        try {
            content = tools.dispatchToolCall(toolName, arguments, memoryKey);
        } catch (Exception e) {
            log.error("MCP tool '{}' threw: {}", toolName, e.getMessage(), e);
            ObjectNode errBlock = mapper.createObjectNode().put("type","text")
                    .put("text","Tool execution failed: " + e.getMessage());
            content = mapper.createArrayNode().add(errBlock);
            isError = true;
        }

        ObjectNode result = mapper.createObjectNode();
        result.set("content", content);
        result.put("isError", isError);
        return success(id, result);
    }

    // ── JSON-RPC helpers ──────────────────────────────────────────────────────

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
