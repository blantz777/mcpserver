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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class McpServiceTest {

  private static HeaderAccessor origin(final String origin) {
    return new HeaderAccessor() {
      @Override
      public List<String> getHeader(final String name) {
        return "Origin".equalsIgnoreCase(name) && origin != null ? List.of(origin) : List.of();
      }

      @Override
      public List<String> getHeaderNames() {
        return origin == null ? List.of() : List.of("Origin");
      }
    };
  }

  @Test
  void loopbackAndAbsentOriginsPassByDefault() {
    final ServerHttpHeaderValidator validator = McpService.originValidator(List.of());
    assertThatCode(() -> validator.validate(origin(null))).doesNotThrowAnyException();
    assertThatCode(() -> validator.validate(origin("http://localhost:1234")))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> validator.validate(origin("http://example.com")))
        .isInstanceOf(ServerTransportSecurityException.class);
  }

  @Test
  void blankAndNullEntriesAreIgnoredAndEntriesAreTrimmed() {
    final ServerHttpHeaderValidator validator =
        McpService.originValidator(Arrays.asList(null, " ", " https://ok.example "));
    assertThatCode(() -> validator.validate(origin("https://ok.example")))
        .doesNotThrowAnyException();
  }

  @Test
  void starAllowsAnyOrigin() {
    assertThat(McpService.originValidator(List.of("*"))).isSameAs(ServerHttpHeaderValidator.NOOP);
  }

  @Test
  void serviceCanBeCreatedAndClosed() {
    final McpService service = new McpService(new TestTools());
    service.close();
    assertThat(service).isNotNull();
  }

  private static MockHttpServletResponse notifyUnknownSession(
      final McpService service, final String charset) throws Exception {
    final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
    request.addHeader("Mcp-Session-Id", "before-restart");
    request.addHeader("Accept", "application/json, text/event-stream");
    request.setContentType("application/json");
    final String body = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/x\"}";
    if (charset == null) {
      request.setContent(body.getBytes(StandardCharsets.UTF_8));
    } else {
      request.setCharacterEncoding(charset);
      request.setContent(body.getBytes(charset));
    }
    final MockHttpServletResponse response = new MockHttpServletResponse();
    service.handle(request, response);
    return response;
  }

  @Test
  void recoveryDecodesItsInternalMessagesLikeTheClientsBody() throws Exception {
    // Outside Spring Boot's forced UTF-8 request encoding, the replayed and internal bodies are
    // decoded with the request's charset.
    for (final String charset : new String[] {null, "UTF-16"}) {
      final McpService service = new McpService(new TestTools(), List.of(), true);
      try {
        assertThat(notifyUnknownSession(service, charset).getStatus()).isEqualTo(202);
        assertThat(service.recoveredSessionCount()).isEqualTo(1);
      } finally {
        service.close();
      }
    }
  }

  @Test
  void withoutRecoveryTheUnknownSessionIsAJsonRpc404() throws Exception {
    final McpService service = new McpService(new TestTools(), List.of(), false);
    try {
      final MockHttpServletResponse response = notifyUnknownSession(service, null);
      assertThat(response.getStatus()).isEqualTo(404);
      assertThat(response.getContentAsString())
          .isEqualTo(
              "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32001,\"message\":\"Session not found\"},"
                  + "\"id\":null}");
    } finally {
      service.close();
    }
  }

  // ── Requests through handle() ─────────────────────────────────────────────

  private static final String INITIALIZE =
      "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
          + "\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
          + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
  private static final String INITIALIZED =
      "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";
  private static final String NOTIFICATION = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/x\"}";
  private static final String ECHO =
      "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\","
          + "\"arguments\":{\"text\":\"hi\"}}}";

  /**
   * A request that runs a hook once, while the SDK handles it: at its {@code n}-th {@code Accept}
   * lookup (the SDK reads the header once per message, and recovery replays the request for the
   * internal initialize and initialized messages).
   */
  private static final class HookedRequest extends MockHttpServletRequest {
    private Runnable hook;
    private int lookupsBeforeHook;

    HookedRequest(final String method) {
      super(method, "/mcp");
    }

    void hookAt(final int lookup, final Runnable action) {
      lookupsBeforeHook = lookup - 1;
      hook = action;
    }

    @Override
    public String getHeader(final String name) {
      if (hook != null && "Accept".equalsIgnoreCase(name) && lookupsBeforeHook-- == 0) {
        final Runnable once = hook;
        hook = null;
        once.run();
      }
      return super.getHeader(name);
    }
  }

  private static <T extends MockHttpServletRequest> T prepare(
      final T request, final String session, final String body) {
    request.setAsyncSupported(true);
    request.addHeader("Accept", "application/json, text/event-stream");
    request.setContentType("application/json");
    if (session != null) {
      request.addHeader("Mcp-Session-Id", session);
    }
    if (body != null) {
      request.setContent(body.getBytes(StandardCharsets.UTF_8));
    }
    return request;
  }

  private static MockHttpServletRequest post(final String session, final String body) {
    return prepare(new MockHttpServletRequest("POST", "/mcp"), session, body);
  }

  private static MockHttpServletResponse send(
      final McpService service, final MockHttpServletRequest request) throws Exception {
    final MockHttpServletResponse response = new MockHttpServletResponse();
    service.handle(request, response);
    return response;
  }

  /** Initializes a session and returns its id. */
  private static String initialize(final McpService service) throws Exception {
    final String session = send(service, post(null, INITIALIZE)).getHeader("Mcp-Session-Id");
    assertThat(session).isNotBlank();
    assertThat(send(service, post(session, INITIALIZED)).getStatus()).isEqualTo(202);
    return session;
  }

  /** Captures what {@link McpService} logs while {@code body} runs. */
  private static List<ILoggingEvent> logsOf(final ThrowingRunnable body) throws Exception {
    final Logger logger = (Logger) LoggerFactory.getLogger(McpService.class);
    final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    appender.start();
    logger.addAppender(appender);
    try {
      body.run();
    } finally {
      logger.detachAppender(appender);
    }
    return appender.list;
  }

  private static List<String> recoveryWarnings(final List<ILoggingEvent> events) {
    return events.stream()
        .filter(e -> e.getLevel() == Level.WARN)
        .map(ILoggingEvent::getFormattedMessage)
        .filter(m -> m.contains("is unknown"))
        .toList();
  }

  /** A block that may throw. */
  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  @Test
  void aClosedServiceAnswers503() throws Exception {
    final McpService service = new McpService(new TestTools());
    service.close();
    final MockHttpServletResponse response = send(service, post(null, INITIALIZE));
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).contains("Server is shutting down");
  }

  @Test
  void keepaliveCommentsStopWhenTheRequestEnds() throws Exception {
    try (McpService service =
        new McpService(new TestTools(), List.of(), false, Duration.ofMillis(10))) {
      final String session = initialize(service);
      final MockHttpServletResponse response = send(service, post(session, ECHO));
      assertThat(response.getContentAsString())
          .startsWith(": stream-start\n\n")
          .contains("echo: hi");
      Thread.sleep(20); // lets a keepalive already running when the request ended finish
      final String settled = response.getContentAsString();
      Thread.sleep(60);
      assertThat(response.getContentAsString()).isEqualTo(settled);
    }
  }

  @Test
  void withRecoveryAMissingSessionHeaderIsStill400() throws Exception {
    try (McpService service = new McpService(new TestTools(), List.of(), true)) {
      final MockHttpServletResponse response = send(service, post(null, ECHO));
      assertThat(response.getStatus()).isEqualTo(400);
      assertThat(response.getContentAsString())
          .contains("Bad Request: Session ID required in mcp-session-id header");
      assertThat(service.recoveredSessionCount()).isZero();
    }
  }

  @Test
  void withRecoveryDeleteEndsTheRecoveredSessionAndAnUnknownOneIs404() throws Exception {
    try (McpService service = new McpService(new TestTools(), List.of(), true)) {
      final MockHttpServletResponse unknown =
          send(service, prepare(new MockHttpServletRequest("DELETE", "/mcp"), "nope", null));
      assertThat(unknown.getStatus()).isEqualTo(404);
      assertThat(unknown.getContentAsString()).contains("Session not found");

      assertThat(send(service, post("old", NOTIFICATION)).getStatus()).isEqualTo(202);
      assertThat(service.recoveredSessionCount()).isEqualTo(1);
      final MockHttpServletResponse deleted =
          send(service, prepare(new MockHttpServletRequest("DELETE", "/mcp"), "old", null));
      assertThat(deleted.getStatus()).isEqualTo(200);
      assertThat(deleted.getContentAsString()).isEmpty();
      assertThat(service.recoveredSessionCount()).isZero();
    }
  }

  @Test
  void aRecoveredSessionServesToolCalls() throws Exception {
    final TestTools tools = new TestTools();
    try (McpService service = new McpService(tools, List.of(), true)) {
      final MockHttpServletResponse response = send(service, post("before-restart", ECHO));
      assertThat(response.getStatus()).isEqualTo(200);
      assertThat(response.getContentType()).startsWith("text/event-stream");
      assertThat(response.getContentAsString()).contains("echo: hi");
      assertThat(tools.memoryKeys.getFirst()).isNotEqualTo("mcp:before-restart");
    }
  }

  @Test
  void theRetryStartsFromACleanResponse() throws Exception {
    try (McpService service = new McpService(new TestTools(), List.of(), true)) {
      final MockHttpServletResponse response = send(service, post("before-restart", NOTIFICATION));
      assertThat(response.getStatus()).isEqualTo(202);
      // Nothing of the held-back 404 (its JSON content type) is left on the 202.
      assertThat(response.getContentType()).isNull();
      assertThat(response.getContentAsString()).isEmpty();
    }
  }

  @Test
  void requestsRacingForOneUnknownSessionShareOneRecoveredSession() throws Exception {
    try (McpService service = new McpService(new TestTools(), List.of(), true)) {
      final MockHttpServletResponse first = new MockHttpServletResponse();
      final HookedRequest second = prepare(new HookedRequest("POST"), "old", NOTIFICATION);
      // While the second request is in the SDK (it is about to get a 404), the first one recovers.
      second.hookAt(
          1,
          () -> {
            try {
              service.handle(post("old", NOTIFICATION), first);
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          });
      final List<ILoggingEvent> logs =
          logsOf(() -> assertThat(send(service, second).getStatus()).isEqualTo(202));
      assertThat(first.getStatus()).isEqualTo(202);
      assertThat(recoveryWarnings(logs)).hasSize(1);
      assertThat(service.recoveredSessionCount()).isEqualTo(1);
    }
  }

  @Test
  void aRecoveredSessionThatDisappearsIsRecoveredAgain() throws Exception {
    final TestTools tools = new TestTools();
    try (McpService service = new McpService(tools, List.of(), true)) {
      assertThat(send(service, post("old", ECHO)).getStatus()).isEqualTo(200);
      final String standIn = tools.memoryKeys.getLast().substring("mcp:".length());
      final MockHttpServletRequest delete =
          prepare(new MockHttpServletRequest("DELETE", "/mcp"), standIn, null);
      assertThat(send(service, delete).getStatus()).isEqualTo(200);

      final List<ILoggingEvent> logs =
          logsOf(() -> assertThat(send(service, post("old", ECHO)).getStatus()).isEqualTo(200));
      assertThat(recoveryWarnings(logs)).hasSize(1);
      assertThat(tools.memoryKeys.getLast()).isNotEqualTo("mcp:" + standIn);
      assertThat(service.recoveredSessionCount()).isEqualTo(1);
    }
  }

  @Test
  void whenRecoveryCannotInitializeTheClientGetsTheOriginal404() throws Exception {
    final McpService service = new McpService(new TestTools(), List.of(), true);
    final HookedRequest request = prepare(new HookedRequest("POST"), "old", NOTIFICATION);
    // The server shuts down while the request is in the SDK: the internal initialize gets 503.
    request.hookAt(1, service::close);
    final List<ILoggingEvent> logs =
        logsOf(
            () -> {
              final MockHttpServletResponse response = send(service, request);
              assertThat(response.getStatus()).isEqualTo(404);
              assertThat(response.getContentAsString()).contains("Session not found");
            });
    assertThat(service.recoveredSessionCount()).isZero();
    assertThat(logs)
        .anySatisfy(
            e -> assertThat(e.getFormattedMessage()).contains("internal initialize returned 503"));
  }

  @Test
  void whenRecoveryCannotFinishTheLifecycleTheClientGetsTheOriginal404() throws Exception {
    final McpService service = new McpService(new TestTools(), List.of(), true);
    final HookedRequest request = prepare(new HookedRequest("POST"), "old", NOTIFICATION);
    // Lookups: the request (404), the internal initialize, then notifications/initialized, during
    // which the server shuts down and drops the new session, so the SDK answers it with 404.
    request.hookAt(3, service::close);
    final List<ILoggingEvent> logs =
        logsOf(
            () -> {
              final MockHttpServletResponse response = send(service, request);
              assertThat(response.getStatus()).isEqualTo(404);
              assertThat(response.getContentAsString()).contains("Session not found");
            });
    assertThat(service.recoveredSessionCount()).isZero();
    assertThat(recoveryWarnings(logs)).isEmpty();
    assertThat(logs)
        .anySatisfy(
            e ->
                assertThat(e.getFormattedMessage())
                    .contains("internal notifications/initialized returned 404"));
  }

  @Test
  void recoveryLogsTheClientIdSanitizedAndShortened() throws Exception {
    try (McpService service = new McpService(new TestTools(), List.of(), true)) {
      final String odd = "x".repeat(100) + "<script>";
      final List<ILoggingEvent> logs =
          logsOf(
              () -> assertThat(send(service, post(odd, NOTIFICATION)).getStatus()).isEqualTo(202));
      assertThat(recoveryWarnings(logs))
          .singleElement()
          .asString()
          .contains("'" + "x".repeat(80) + "'");
      final List<ILoggingEvent> shortLogs =
          logsOf(
              () ->
                  assertThat(send(service, post("a b", NOTIFICATION)).getStatus()).isEqualTo(202));
      assertThat(recoveryWarnings(shortLogs)).singleElement().asString().contains("'a_b'");
    }
  }
}
