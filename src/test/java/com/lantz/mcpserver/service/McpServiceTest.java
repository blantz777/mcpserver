package com.lantz.mcpserver.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.server.transport.HeaderAccessor;
import io.modelcontextprotocol.server.transport.ServerHttpHeaderValidator;
import io.modelcontextprotocol.server.transport.ServerTransportSecurityException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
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
}
