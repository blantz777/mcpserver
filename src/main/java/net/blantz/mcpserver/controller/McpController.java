/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This library is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.mcpserver.controller;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import net.blantz.mcpserver.service.McpService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * MCP (Model Context Protocol) Streamable HTTP endpoint at {@code /mcp}.
 *
 * <p>Thin controller: the request is handed, unparsed, to {@link McpService}, whose MCP Java SDK
 * transport reads the JSON-RPC body and writes the response itself.
 *
 * <ul>
 *   <li>{@code POST /mcp} — all MCP JSON-RPC messages (answered on an SSE stream; notifications and
 *       responses with 202)
 *   <li>{@code DELETE /mcp} — ends the session named by {@code Mcp-Session-Id}
 *   <li>{@code GET /mcp} — 405: no server-initiated SSE stream is offered
 * </ul>
 */
@RestController
@RequestMapping("/mcp")
public class McpController {

  private final McpService service;

  /**
   * Creates a controller backed by the given MCP service.
   *
   * @param service the {@link McpService} that implements the transport
   */
  public McpController(final McpService service) {
    this.service = service;
  }

  /**
   * Handles a JSON-RPC message.
   *
   * @param request the HTTP request (body read by the SDK)
   * @param response the HTTP response (written by the SDK)
   * @throws ServletException if the SDK transport fails
   * @throws IOException if reading or writing fails
   */
  @PostMapping
  public void handleJsonRpc(final HttpServletRequest request, final HttpServletResponse response)
      throws ServletException, IOException {
    service.handle(request, response);
  }

  /**
   * Terminates an MCP session.
   *
   * @param request the HTTP request carrying {@code Mcp-Session-Id}
   * @param response the HTTP response
   * @throws ServletException if the SDK transport fails
   * @throws IOException if writing fails
   */
  @DeleteMapping
  public void endSession(final HttpServletRequest request, final HttpServletResponse response)
      throws ServletException, IOException {
    service.handle(request, response);
  }

  /**
   * Returns HTTP 405 Method Not Allowed for {@code GET /mcp}.
   *
   * <p>Signals to MCP clients that this server does not offer a server-initiated SSE stream; all
   * messages flow over {@code POST} request/response streams.
   *
   * @return a 405 response with no body
   */
  @GetMapping
  public ResponseEntity<Void> noSseChannel() {
    return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
  }
}
