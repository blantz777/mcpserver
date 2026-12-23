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

import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.TypeRef;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpServerSession;
import io.modelcontextprotocol.spec.McpServerTransport;
import io.modelcontextprotocol.spec.McpServerTransportProvider;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.jspecify.annotations.Nullable;
import reactor.core.publisher.Mono;

/**
 * Single-session stdio transport for the SDK server, driven synchronously by {@link
 * StdioMcpServer}.
 *
 * <p>The SDK's own {@code StdioServerTransportProvider} reads stdin on a background thread, ends
 * the session on the first malformed line, drops responses still in flight when stdin closes, and
 * gives the caller no way to wait for the end of the input. This transport leaves reading to {@link
 * StdioMcpServer} (which handles each line to completion, answers a malformed line with a JSON-RPC
 * parse error and carries on, and returns at EOF) and only writes: each outbound message is one
 * line of JSON on the output stream. The SDK session still does all protocol work.
 */
final class StdioTransportProvider implements McpServerTransportProvider {

  private final McpJsonMapper json;
  private final OutputStream out;
  private final Transport transport = new Transport();
  private @Nullable McpServerSession session;

  /**
   * Creates the transport.
   *
   * @param json the JSON mapper used to serialize outbound messages
   * @param out the stream (normally {@code System.out}) the messages are written to
   */
  StdioTransportProvider(final McpJsonMapper json, final OutputStream out) {
    this.json = json;
    this.out = out;
  }

  @Override
  public void setSessionFactory(final McpServerSession.Factory sessionFactory) {
    this.session = sessionFactory.create(transport);
  }

  /**
   * Returns the single session (created when the SDK server is built).
   *
   * @return the session
   */
  McpServerSession session() {
    return Objects.requireNonNull(session, "no session yet: setSessionFactory was not called");
  }

  @Override
  public Mono<Void> notifyClients(final String method, final Object params) {
    return session().sendNotification(method, params);
  }

  @Override
  public Mono<Void> notifyClient(final String sessionId, final String method, final Object params) {
    return session().sendNotification(method, params);
  }

  @Override
  public Mono<Void> closeGracefully() {
    return session().closeGracefully();
  }

  /**
   * Writes one message as a single line.
   *
   * @param message the JSON-RPC message
   */
  void write(final McpSchema.JSONRPCMessage message) {
    try {
      // Jackson escapes control characters inside strings, so the JSON text has no raw newline.
      writeLine(json.writeValueAsString(message));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /**
   * Writes one line of already-serialized JSON.
   *
   * @param jsonText the JSON text, without a line terminator
   * @throws IOException if the output stream fails
   */
  void writeLine(final String jsonText) throws IOException {
    final byte[] line = (jsonText + "\n").getBytes(StandardCharsets.UTF_8);
    synchronized (out) {
      out.write(line);
      out.flush();
    }
  }

  /** The session's transport: writes go straight to the output stream. */
  private final class Transport implements McpServerTransport {

    @Override
    public Mono<Void> sendMessage(final McpSchema.JSONRPCMessage message) {
      return Mono.fromRunnable(() -> write(message));
    }

    @Override
    public <T> T unmarshalFrom(final Object data, final TypeRef<T> typeRef) {
      return json.convertValue(data, typeRef);
    }

    @Override
    public Mono<Void> closeGracefully() {
      return Mono.empty();
    }
  }
}
