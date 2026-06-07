package com.lantz.mcpserver.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.service.McpService;
import jakarta.servlet.http.HttpServletResponse;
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
 *   <li>{@code POST /mcp} — all MCP JSON-RPC messages; returns JSON or SSE depending on
 *       the {@code Accept} header and method name</li>
 *   <li>{@code GET /mcp} — returns 405 (no SSE subsidiary channel)</li>
 * </ul>
 *
 * <p><b>SSE keepalive for long-running tools</b></p>
 * <p>When the client sends {@code Accept: text/event-stream} and the JSON-RPC method is
 * {@code tools/call}, the response is an SSE stream.  Periodic comment keepalives keep
 * the connection alive while the tool runs; the final {@code data:} event carries the
 * JSON-RPC result.  All other methods always return {@code application/json}.</p>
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
     * <p>When the request is {@code tools/call} and the client accepts
     * {@code text/event-stream}, delegates to
     * {@link McpService#handleToolsCallSse(JsonNode, String)} and returns an
     * {@link SseEmitter} that sends keepalives while the tool runs.
     * All other requests delegate to {@link McpService#handleJsonRpc(JsonNode, String)}
     * and return a plain JSON-RPC response.</p>
     *
     * @param body      the JSON-RPC request body
     * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
     * @param accept    the {@code Accept} header value (may be {@code null})
     * @return a JSON-RPC response ({@link ResponseEntity}) or an SSE stream
     *         ({@link SseEmitter}) for long-running tool calls
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
    public Object handleJsonRpc(
            @RequestBody JsonNode body,
            @RequestHeader(value = "Mcp-Session-Id", required = false) String sessionId,
            @RequestHeader(value = "Accept",         required = false) String accept,
            HttpServletResponse httpResp) throws Exception {

        String  method   = body.path("method").asText("");
        boolean wantsSse = "tools/call".equals(method)
                && accept != null
                && accept.contains("text/event-stream");

        if (wantsSse) {
            service.handleToolsCallSse(body, sessionId, httpResp);
            return null;
        }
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
