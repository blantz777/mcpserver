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
package net.blantz.mcpserver.service;

import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import net.blantz.mcpserver.config.McpAutoConfiguration;
import net.blantz.mcpserver.config.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;

/**
 * MCP stdio transport, built on the official MCP Java SDK.
 *
 * <p>An MCP client (e.g. Claude Code) launches the application as a subprocess and exchanges
 * newline-delimited JSON-RPC 2.0 messages over stdin/stdout. The SDK server session handles the
 * protocol — {@code initialize} with version negotiation (2024-11-05 through 2025-11-25), {@code
 * ping}, {@code tools/list}, {@code tools/call}, {@code prompts/list}, {@code prompts/get}, and
 * errors for unknown methods — while the tools come from the injected {@link McpToolProvider} (see
 * {@link McpToolBridge}).
 *
 * <p>Registered automatically by {@link McpAutoConfiguration} when Spring MVC ({@code
 * DispatcherServlet}) is absent or {@code mcp.server.http=false}. As a {@link CommandLineRunner} it
 * starts reading as soon as the Spring context is ready and blocks until the client closes stdin.
 * Messages are handled one at a time, in order, so every request read before EOF is answered. A
 * line that is not a JSON-RPC message is answered with a {@code -32700} parse error and skipped.
 *
 * <p>Nothing else may write to {@code System.out} while the server runs (send logs to stderr).
 */
public class StdioMcpServer implements CommandLineRunner {

  private static final Logger log = LoggerFactory.getLogger(StdioMcpServer.class);

  private final McpToolProvider tools;
  private final InputStream input;
  private final OutputStream output;

  /**
   * Creates a stdio server on {@code System.in} / {@code System.out}.
   *
   * @param tools the {@link McpToolProvider} whose tools are exposed over stdin/stdout
   */
  public StdioMcpServer(final McpToolProvider tools) {
    this(tools, System.in, System.out);
  }

  /**
   * Creates a stdio server on the given streams.
   *
   * @param tools the tool provider
   * @param input the stream messages are read from
   * @param output the stream responses are written to
   */
  StdioMcpServer(final McpToolProvider tools, final InputStream input, final OutputStream output) {
    this.tools = tools;
    this.input = input;
    this.output = output;
  }

  /** Invoked by Spring Boot after context startup — blocks until stdin is closed. */
  @Override
  public void run(final String... args) {
    log.info("StdioMcpServer started — reading JSON-RPC from stdin");
    final StdioTransportProvider transport = new StdioTransportProvider(McpToolBridge.JSON, output);
    final McpSyncServer server =
        new McpToolBridge(tools, "stdio:")
            .build(McpServer.sync(transport).immediateExecution(true));
    serveThenClose(transport, server);
    log.info("StdioMcpServer stopped — stdin closed");
  }

  /**
   * Serves stdin until it ends, then closes the SDK server. Excluded from mutation testing
   * (build.gradle): by then the stdio session has nothing in flight and its transport's close is a
   * no-op, so whether the close ran is not observable.
   */
  private void serveThenClose(final StdioTransportProvider transport, final McpSyncServer server) {
    try {
      serve(transport);
    } finally {
      server.closeGracefully();
    }
  }

  /** Reads stdin line by line until it ends, handling each line to completion. */
  private void serve(final StdioTransportProvider transport) {
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        if (!line.isBlank()) {
          handleLine(transport, line);
        }
      }
    } catch (IOException e) {
      log.error("StdioMcpServer stopped reading stdin", e);
    }
  }

  /** Handles one input line to completion (its response, if any, is written before returning). */
  private static void handleLine(final StdioTransportProvider transport, final String line)
      throws IOException {
    try {
      dispatch(transport, McpSchema.deserializeJsonRpcMessage(McpToolBridge.JSON, line), line);
    } catch (IOException | IllegalArgumentException e) {
      log.warn("Not a JSON-RPC message: {}", line);
      transport.writeLine(
          "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":"
              + McpSchema.ErrorCodes.PARSE_ERROR
              + ",\"message\":\"Parse error\"}}");
    }
  }

  /** Lets the SDK session handle one parsed message; a failure is logged, never thrown. */
  private static void dispatch(
      final StdioTransportProvider transport,
      final McpSchema.JSONRPCMessage message,
      final String line) {
    try {
      transport.session().handle(message).block();
    } catch (RuntimeException e) {
      log.warn("Error handling message: {}", line, e);
    }
  }
}
