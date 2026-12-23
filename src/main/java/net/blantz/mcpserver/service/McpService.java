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
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import net.blantz.mcpserver.config.McpToolProvider;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * MCP Streamable HTTP server, built on the official MCP Java SDK.
 *
 * <p>Owns an SDK {@link HttpServletStreamableServerTransportProvider} plus the {@link
 * McpSyncServer} built on it from the {@link McpToolProvider} (see {@link McpToolBridge}). {@link
 * net.blantz.mcpserver.controller.McpController} hands every {@code POST}/{@code DELETE /mcp} to
 * {@link #handle}. The SDK implements the protocol:
 *
 * <ul>
 *   <li>{@code initialize} with protocol-version negotiation (2025-03-26, 2025-06-18, 2025-11-25 —
 *       the versions that define Streamable HTTP) and a server-generated {@code Mcp-Session-Id}
 *   <li>session validation — a request without {@code Mcp-Session-Id} is rejected with 400, one
 *       with an unknown or expired id with 404 (clients then re-initialize); {@code DELETE} ends a
 *       session
 *   <li>{@code Accept} must list both {@code application/json} and {@code text/event-stream}; the
 *       body must be {@code application/json} (415 otherwise)
 *   <li>every request is answered on an SSE stream; notifications and responses get 202
 * </ul>
 *
 * <p>On top of the SDK this class adds:
 *
 * <ul>
 *   <li><b>Origin validation</b> (DNS-rebinding protection): a request without {@code Origin}, or
 *       with a loopback origin ({@code localhost}, {@code 127.0.0.1}, {@code [::1]}, any port, http
 *       or https), is accepted; any other origin must be on the {@code mcp.server.allowed-origins}
 *       list, otherwise the request is rejected with 403. An entry may use a wildcard port ({@code
 *       http://host:*}); a single {@code *} entry disables the check.
 *   <li><b>SSE keepalive</b> — see {@link SseKeepAliveResponse}: the stream is committed at once
 *       and a comment is written every {@value #KEEPALIVE_SECS}s while a tool runs.
 * </ul>
 */
public class McpService implements AutoCloseable {

  /** Interval between SSE keepalive comments while a request is being handled. */
  public static final long KEEPALIVE_SECS = 15L;

  /**
   * How often idle sessions are evicted; a session is evicted after one to two intervals without a
   * request, and its client then gets 404 and must re-initialize. Generous (the SDK default is 30
   * minutes) because long-lived interactive clients such as Claude Code may idle for hours, and a
   * session costs only a few objects.
   */
  public static final Duration SESSION_SWEEP_INTERVAL = Duration.ofHours(12);

  /** Origins always accepted: the loopback host names, on any port, over http or https. */
  public static final List<String> LOOPBACK_ORIGINS =
      List.of(
          "http://localhost:*",
          "https://localhost:*",
          "http://127.0.0.1:*",
          "https://127.0.0.1:*",
          "http://[::1]:*",
          "https://[::1]:*");

  /** Daemon scheduler shared by all keepalive tasks. */
  private static final ScheduledExecutorService KEEPALIVE_SCHEDULER =
      Executors.newSingleThreadScheduledExecutor(
          r -> {
            final Thread thread = new Thread(r, "mcp-keepalive");
            thread.setDaemon(true);
            return thread;
          });

  /** Largest request body accepted (the SDK's default limit, set explicitly on the transport). */
  static final int MAX_BODY_BYTES = 16 * 1024 * 1024;

  private static final String POST = "POST";

  /** Longest client session id written to the log. */
  private static final int MAX_LOGGED_ID = 80;

  private static final Logger log = LoggerFactory.getLogger(McpService.class);

  private static final String INITIALIZE_JSON =
      "{\"jsonrpc\":\"2.0\",\"id\":\"session-recovery\",\"method\":\"initialize\",\"params\":{"
          + "\"protocolVersion\":\""
          + McpToolProvider.PROTOCOL_VERSION
          + "\",\"capabilities\":{},"
          + "\"clientInfo\":{\"name\":\"recovered-session\",\"version\":\"0\"}}}";

  private static final String INITIALIZED_JSON =
      "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";

  private final HttpServletStreamableServerTransportProvider transport;
  private final McpSyncServer server;
  private final McpToolBridge bridge;
  private final Duration keepAliveInterval;
  private final boolean sessionRecovery;

  /** Session recovery: client-held (unknown) session id → the server session created for it. */
  private final Map<String, String> recoveredSessions = new ConcurrentHashMap<>();

  private final Object recoveryLock = new Object();

  /**
   * Creates a service that accepts only loopback (or absent) {@code Origin} headers.
   *
   * @param tools the {@link McpToolProvider} whose tools are exposed over MCP
   */
  public McpService(final McpToolProvider tools) {
    this(tools, List.of());
  }

  /**
   * Creates a service.
   *
   * @param tools the {@link McpToolProvider} whose tools are exposed over MCP
   * @param allowedOrigins extra allowed {@code Origin} values (beyond {@link #LOOPBACK_ORIGINS});
   *     {@code "*"} allows any origin
   */
  public McpService(final McpToolProvider tools, final List<String> allowedOrigins) {
    this(tools, allowedOrigins, false);
  }

  /**
   * Creates a service.
   *
   * @param tools the {@link McpToolProvider} whose tools are exposed over MCP
   * @param allowedOrigins extra allowed {@code Origin} values (beyond {@link #LOOPBACK_ORIGINS});
   *     {@code "*"} allows any origin
   * @param sessionRecovery when {@code true}, a request carrying an unknown {@code Mcp-Session-Id}
   *     (e.g. one issued before a server restart) is served on a session created for it instead of
   *     being rejected with 404 — see {@link #handle}
   */
  public McpService(
      final McpToolProvider tools,
      final List<String> allowedOrigins,
      final boolean sessionRecovery) {
    this(tools, allowedOrigins, sessionRecovery, Duration.ofSeconds(KEEPALIVE_SECS));
  }

  /**
   * Creates a service with a custom keepalive interval (for tests).
   *
   * @param tools the tool provider
   * @param allowedOrigins extra allowed origins
   * @param sessionRecovery whether unknown session ids are recovered
   * @param keepAliveInterval the time between SSE keepalive comments
   */
  McpService(
      final McpToolProvider tools,
      final List<String> allowedOrigins,
      final boolean sessionRecovery,
      final Duration keepAliveInterval) {
    this.keepAliveInterval = keepAliveInterval;
    this.sessionRecovery = sessionRecovery;
    this.transport =
        HttpServletStreamableServerTransportProvider.builder()
            .jsonMapper(McpToolBridge.JSON)
            .mcpEndpoint("/mcp")
            .httpHeaderValidator(originValidator(allowedOrigins))
            // No GET listening stream is offered (GET /mcp is 405), so there is nothing for the
            // SDK's own ping scheduler to keep alive; request streams use SseKeepAliveResponse.
            .keepAliveInterval(null)
            .sessionSweepInterval(SESSION_SWEEP_INTERVAL)
            // Session recovery buffers a body itself and relies on this limit (see
            // postWithRecovery).
            .maxRequestSize(MAX_BODY_BYTES)
            .build();
    this.bridge = new McpToolBridge(tools, "mcp:");
    this.server = bridge.build(McpServer.sync(transport));
  }

  /**
   * Re-reads the provider's tools and registers the ones added since startup (and drops removed
   * ones), so a tool from an MCP server that connected late can be listed and called. Clients see
   * the change on their next {@code tools/list}.
   *
   * @return the names added ({@code +name}) and removed ({@code -name})
   */
  public List<String> refreshTools() {
    final List<String> changes = bridge.sync(server);
    if (!changes.isEmpty()) log.info("McpService: tools refreshed {}", changes);
    return changes;
  }

  /**
   * Builds the {@code Origin} validator: loopback origins plus {@code allowedOrigins}; requests
   * without an {@code Origin} header always pass.
   *
   * @param allowedOrigins extra allowed origins; {@code "*"} disables the check
   * @return the validator
   */
  static ServerHttpHeaderValidator originValidator(final List<String> allowedOrigins) {
    final List<String> extra = new ArrayList<>();
    for (final String origin : allowedOrigins) {
      // A blank entry needs no filtering: it never matches, since a blank Origin is not checked.
      if (origin != null) {
        extra.add(origin.strip());
      }
    }
    final ServerHttpHeaderValidator validator;
    if (extra.contains("*")) {
      validator = ServerHttpHeaderValidator.NOOP;
    } else {
      validator =
          DefaultServerTransportSecurityValidator.builder()
              .allowedOrigins(LOOPBACK_ORIGINS)
              .allowedOrigins(extra)
              .build();
    }
    return validator;
  }

  /**
   * Handles one HTTP request to the MCP endpoint ({@code POST} or {@code DELETE}).
   *
   * <p>Transport-level errors (missing or unknown session, bad {@code Accept} or {@code
   * Content-Type}, forbidden {@code Origin}, unparseable body) are answered with a JSON-RPC error
   * object — see {@link JsonRpcErrorResponse}.
   *
   * <p>With session recovery on, a {@code POST} whose {@code Mcp-Session-Id} the server does not
   * know is not rejected: the server runs an internal {@code initialize} (latest protocol version,
   * empty client capabilities) and {@code notifications/initialized}, remembers the new session
   * under the client's id, logs a WARN once, and replays the request on it. Later requests with
   * that id go to the same session; a {@code DELETE} ends it. If the SDK does not accept both
   * internal messages, the client gets the original 404. A request without the header is still
   * rejected with 400. Only the SDK's public HTTP behaviour is used — no SDK internals.
   *
   * @param request the servlet request
   * @param response the servlet response
   * @throws ServletException if the SDK transport fails
   * @throws IOException if reading the request or writing the response fails
   */
  public void handle(final HttpServletRequest request, final HttpServletResponse response)
      throws ServletException, IOException {
    final String clientId = request.getHeader(SessionRequest.SESSION_HEADER);
    // A blank id needs no check of its own: the SDK rejects it with 400 (never 404) either way.
    if (!sessionRecovery || clientId == null) {
      dispatch(request, response).finish();
    } else if (POST.equalsIgnoreCase(request.getMethod())) {
      postWithRecovery(request, response, clientId);
    } else {
      // DELETE (the only other method routed here) ends the session the client id stands for.
      final String serverId = recoveredSessions.getOrDefault(clientId, clientId);
      recoveredSessions.remove(clientId);
      dispatch(new SessionRequest(request, serverId, null), response).finish();
    }
  }

  /** Runs one request through the SDK; the returned wrapper still holds back any error. */
  private JsonRpcErrorResponse dispatch(
      final HttpServletRequest request, final HttpServletResponse response)
      throws ServletException, IOException {
    final JsonRpcErrorResponse errors = new JsonRpcErrorResponse(response);
    final SseKeepAliveResponse wrapped =
        new SseKeepAliveResponse(errors, KEEPALIVE_SCHEDULER, keepAliveInterval);
    try {
      // For POST the SDK blocks until the response stream has been completed.
      transport.service(request, wrapped);
    } finally {
      wrapped.stopKeepAlive();
    }
    return errors;
  }

  private void postWithRecovery(
      final HttpServletRequest request, final HttpServletResponse response, final String clientId)
      throws ServletException, IOException {
    // One byte more than the limit is enough to tell an oversized body: the SDK answers a replayed
    // body longer than MAX_BODY_BYTES with 413 before it looks at the session.
    final byte[] body = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
    final String serverId = recoveredSessions.getOrDefault(clientId, clientId);
    JsonRpcErrorResponse outcome = dispatch(new SessionRequest(request, serverId, body), response);
    if (outcome.errorStatus() == HttpServletResponse.SC_NOT_FOUND) {
      outcome = retryRecovered(request, response, clientId, serverId, body, outcome);
    }
    outcome.finish();
  }

  /**
   * Retries a request whose session was unknown on a recovered session.
   *
   * @return the retry's outcome, or {@code failed} when no session could be recovered
   */
  private JsonRpcErrorResponse retryRecovered(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final String clientId,
      final String serverId,
      final byte[] body,
      final JsonRpcErrorResponse failed)
      throws ServletException, IOException {
    final String recovered = recover(request, response, clientId, serverId);
    JsonRpcErrorResponse outcome = failed;
    if (recovered != null) {
      response.reset(); // nothing was committed: the error was held back
      outcome = dispatch(new SessionRequest(request, recovered, body), response);
    }
    return outcome;
  }

  /**
   * Creates a server session standing in for the unknown client session {@code clientId}.
   *
   * @return the new server session id, or {@code null} if no session could be started
   */
  private @Nullable String recover(
      final HttpServletRequest request,
      final HttpServletResponse response,
      final String clientId,
      final String failedId)
      throws ServletException, IOException {
    synchronized (recoveryLock) {
      String serverId = recoveredSessions.get(clientId);
      if (serverId == null || serverId.equals(failedId)) { // else: recovered by another request
        serverId = startSession(request, response);
        if (serverId != null) {
          recoveredSessions.put(clientId, serverId);
          log.warn(
              "MCP session '{}' is unknown (server restarted or session expired); serving it on"
                  + " new session {} (mcp.server.session-recovery=true)",
              printable(clientId),
              serverId);
        }
      }
      return serverId;
    }
  }

  /**
   * Starts a server session through the SDK's HTTP path: {@code initialize}, then {@code
   * notifications/initialized}, both answered into {@link CapturingResponse}s.
   *
   * @return the new session id, or {@code null} (logged) if the SDK did not accept both messages
   */
  private @Nullable String startSession(
      final HttpServletRequest request, final HttpServletResponse response)
      throws ServletException, IOException {
    final Charset charset = charsetOf(request);
    final CapturingResponse init = new CapturingResponse(response);
    transport.service(new SessionRequest(request, null, INITIALIZE_JSON.getBytes(charset)), init);
    // The SDK sets the session header only on a successful initialize.
    final String serverId = init.getHeader(SessionRequest.SESSION_HEADER);
    @Nullable String started = null;
    if (serverId == null) {
      log.error("MCP session recovery failed: internal initialize returned {}", init.getStatus());
    } else {
      final CapturingResponse initialized = new CapturingResponse(response);
      transport.service(
          new SessionRequest(request, serverId, INITIALIZED_JSON.getBytes(charset)), initialized);
      if (initialized.getStatus() == HttpServletResponse.SC_ACCEPTED) {
        started = serverId;
      } else {
        log.error(
            "MCP session recovery failed: internal notifications/initialized returned {}",
            initialized.getStatus());
      }
    }
    return started;
  }

  /** The charset the SDK will decode a replayed body with (that of the client's request). */
  private static Charset charsetOf(final HttpServletRequest request) {
    final String encoding = request.getCharacterEncoding();
    return encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
  }

  /** A client-supplied id made safe for a log line. */
  private static String printable(final String clientId) {
    final String safe = clientId.replaceAll("[^A-Za-z0-9._:-]", "_");
    return safe.substring(0, Math.min(safe.length(), MAX_LOGGED_ID));
  }

  /**
   * Returns how many client session ids are currently served on recovered sessions.
   *
   * @return the number of recovered sessions
   */
  int recoveredSessionCount() {
    return recoveredSessions.size();
  }

  /** Closes all sessions and stops the SDK server. */
  @Override
  public void close() {
    server.closeGracefully();
  }
}
