package com.lantz.mcpserver.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.service.McpService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * MCP (Model Context Protocol) server — Streamable HTTP transport entry point.
 *
 * <p>Thin controller: maps HTTP requests to {@link McpService} and returns the result.
 * All JSON-RPC 2.0 dispatch and protocol logic lives in {@link McpService}.</p>
 *
 * <p><b>Endpoints</b></p>
 * <ul>
 *   <li>{@code POST /mcp} — all MCP JSON-RPC messages</li>
 *   <li>{@code GET /mcp} — returns 405 (no SSE subsidiary channel)</li>
 * </ul>
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

    private final McpService service;

    /**
     * Creates a controller backed by the given MCP service.
     *
     * @param service the {@link McpService} that handles all JSON-RPC dispatch
     */
    public McpController(McpService service) {
        this.service = service;
    }

    /**
     * Main JSON-RPC 2.0 entry point for all MCP messages.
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
        return service.handleJsonRpc(body, sessionId);
    }

    /**
     * Returns HTTP 405 Method Not Allowed for {@code GET /mcp}.
     *
     * <p>Signals to MCP clients that this server does not support a persistent SSE
     * subsidiary channel; clients should use request/response mode only.</p>
     *
     * @return a 405 response with no body
     */
    @GetMapping
    public ResponseEntity<Void> noSseChannel() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }
}
