package com.lantz.mcpserver.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.mcpserver.service.McpService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * MCP (Model Context Protocol) server — Streamable HTTP transport entry point.
 *
 * <p>Thin controller: maps HTTP requests to {@link McpService} and returns the result. All JSON-RPC
 * 2.0 dispatch and protocol logic lives in {@link McpService}.
 *
 * <p><b>Endpoints</b>
 *
 * <ul>
 *   <li>{@code POST /mcp} — all MCP JSON-RPC messages; returns JSON or SSE depending on the {@code
 *       Accept} header and method name
 *   <li>{@code GET /mcp} — returns 405 (no SSE subsidiary channel)
 * </ul>
 *
 * <p><b>SSE keepalive for long-running tools</b>
 *
 * <p>When the client sends {@code Accept: text/event-stream} and the JSON-RPC method is {@code
 * tools/call}, the response is an SSE stream. Periodic comment keepalives keep the connection alive
 * while the tool runs; the final {@code data:} event carries the JSON-RPC result. All other methods
 * always return {@code application/json}.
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
  public McpController(final McpService service) {
    this.service = service;
  }

  /**
   * Main JSON-RPC 2.0 entry point for all MCP messages.
   *
   * <p>When the request is {@code tools/call} and the client accepts {@code text/event-stream},
   * delegates to {@link McpService#handleToolsCallSse(JsonNode, String, HttpServletResponse)} which
   * writes SSE events directly to the response. All other requests delegate to {@link
   * McpService#handleJsonRpc(JsonNode, String)} and return a plain JSON-RPC response.
   *
   * @param body the JSON-RPC request body
   * @param sessionId optional {@code Mcp-Session-Id} from a prior {@code initialize} call
   * @param accept the {@code Accept} header value (may be {@code null})
   * @param httpResp the HTTP response; used directly for SSE tool-call streaming
   * @return a JSON-RPC {@link ResponseEntity} for non-SSE requests, or {@code null} when SSE has
   *     been written directly to {@code httpResp}
   * @throws Exception if the SSE write or tool dispatch throws an unhandled exception
   */
  @PostMapping(
      consumes = MediaType.APPLICATION_JSON_VALUE,
      produces = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE})
  public Object handleJsonRpc(
      @RequestBody final JsonNode body,
      @RequestHeader(value = "Mcp-Session-Id", required = false) final String sessionId,
      @RequestHeader(value = "Accept", required = false) final String accept,
      final HttpServletResponse httpResp)
      throws Exception {

    final String method = body.path("method").asText("");
    final boolean wantsSse =
        "tools/call".equals(method) && accept != null && accept.contains("text/event-stream");

    final Object result;
    if (wantsSse) {
      service.handleToolsCallSse(body, sessionId, httpResp);
      result = null;
    } else {
      result = service.handleJsonRpc(body, sessionId);
    }
    return result;
  }

  /**
   * Returns HTTP 405 Method Not Allowed for {@code GET /mcp}.
   *
   * <p>Signals to MCP clients that this server does not support a persistent SSE subsidiary
   * channel; clients should use request/response mode only.
   *
   * @return a 405 response with no body
   */
  @GetMapping
  public ResponseEntity<Void> noSseChannel() {
    return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
  }
}
