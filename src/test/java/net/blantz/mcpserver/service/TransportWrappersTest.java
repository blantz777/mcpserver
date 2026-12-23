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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class TransportWrappersTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  @ParameterizedTest
  @CsvSource({
    "400, , -32700, Parse error",
    "400, Invalid message format: x, -32700, Parse error",
    "400, text/event-stream required in Accept header, -32600,"
        + " Bad Request: text/event-stream required in Accept header",
    "403, , -32000, Forbidden: Origin not allowed",
    "404, Session not found: abc, -32001, Session not found",
    "413, , -32600, Request body too large",
    "415, , -32600, Unsupported Media Type: Content-Type must be application/json",
    "503, , -32000, Server is shutting down",
    "500, Error processing message: boom, -32603, Internal error"
  })
  void errorBodies(final int status, final String sdk, final int code, final String message)
      throws Exception {
    final JsonNode body = MAPPER.readTree(JsonRpcErrorResponse.errorBody(status, sdk));
    assertThat(body.path("jsonrpc").asText()).isEqualTo("2.0");
    assertThat(body.path("id").isNull()).isTrue();
    assertThat(body.path("error").path("code").asInt()).isEqualTo(code);
    assertThat(body.path("error").path("message").asText()).isEqualTo(message);
  }

  @Test
  void errorResponseHoldsBackTheSdkBodyAndWritesJsonRpc() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final JsonRpcErrorResponse response = new JsonRpcErrorResponse(raw);
    response.setStatus(400);
    assertThat(response.getStatus()).isEqualTo(400);
    response.getWriter().write("{\"jsonRpcError\":{\"code\":-32601,\"message\":\"Bad thing\"}");
    response.getWriter().write(",\"stackTrace\":[]}");
    assertThat(raw.getContentAsString()).isEmpty();
    response.finish();
    assertThat(raw.getStatus()).isEqualTo(400);
    assertThat(raw.getContentAsString()).contains("Bad Request: Bad thing").doesNotContain("stack");
    // A complete, committed UTF-8 JSON body with its length declared.
    assertThat(raw.getContentType()).isEqualTo("application/json;charset=UTF-8");
    assertThat(raw.getCharacterEncoding()).isEqualTo("UTF-8");
    assertThat(raw.getContentLength()).isEqualTo(raw.getContentAsByteArray().length).isPositive();
    assertThat(raw.isCommitted()).isTrue();
  }

  @Test
  void errorResponseHandlesSendErrorAndNonJsonBodies() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final JsonRpcErrorResponse response = new JsonRpcErrorResponse(raw);
    response.sendError(403, "Invalid Origin header");
    response.finish();
    assertThat(raw.getContentAsString()).contains("Forbidden");

    final MockHttpServletResponse raw2 = new MockHttpServletResponse();
    final JsonRpcErrorResponse other = new JsonRpcErrorResponse(raw2);
    other.sendError(500);
    other.getWriter().write("not json");
    other.finish();
    assertThat(raw2.getContentAsString()).contains("Internal error");

    final MockHttpServletResponse raw3 = new MockHttpServletResponse();
    final JsonRpcErrorResponse text = new JsonRpcErrorResponse(raw3);
    text.sendError(400);
    text.getWriter().write("{\"jsonRpcError\":{\"message\":5}}");
    text.finish();
    assertThat(raw3.getContentAsString()).contains("Parse error");
  }

  @Test
  void successfulResponsesPassThrough() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final JsonRpcErrorResponse response = new JsonRpcErrorResponse(raw);
    response.setStatus(202);
    response.getWriter().write("ok");
    response.finish();
    assertThat(response.errorStatus()).isZero();
    assertThat(response.getStatus()).isEqualTo(202);
    assertThat(raw.getContentAsString()).isEqualTo("ok");
  }

  @Test
  void capturingResponseKeepsEverything() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final CapturingResponse response = new CapturingResponse(raw);
    response.setContentType("application/json");
    response.setCharacterEncoding("UTF-8");
    response.addHeader("Mcp-Session-Id", "s");
    response.getWriter().write("{}");
    assertThat(response.getHeader("mcp-session-id")).isEqualTo("s");
    assertThat(response.body()).isEqualTo("{}");
    assertThat(response.getStatus()).isEqualTo(200);
    response.sendError(404);
    assertThat(response.getStatus()).isEqualTo(404);
    response.sendError(500, "x");
    assertThat(response.getStatus()).isEqualTo(500);
    response.setStatus(202);
    assertThat(response.getStatus()).isEqualTo(202);
    assertThat(raw.getContentAsString()).isEmpty();
    assertThat(raw.getHeader("Mcp-Session-Id")).isNull();
  }

  @Test
  void sessionRequestReplacesHeaderAndBody() throws Exception {
    final MockHttpServletRequest raw = new MockHttpServletRequest("POST", "/mcp");
    raw.addHeader("Mcp-Session-Id", "old");
    raw.addHeader("Accept", "a");
    raw.setContent("original".getBytes(StandardCharsets.UTF_8));

    final SessionRequest replaced =
        new SessionRequest(raw, "new", "body".getBytes(StandardCharsets.UTF_8));
    assertThat(replaced.getHeader("mcp-session-id")).isEqualTo("new");
    assertThat(Collections.list(replaced.getHeaders("Mcp-Session-Id"))).containsExactly("new");
    assertThat(Collections.list(replaced.getHeaders("Accept"))).containsExactly("a");
    assertThat(replaced.getHeader("Accept")).isEqualTo("a");
    assertThat(Collections.list(replaced.getHeaderNames()))
        .containsExactlyInAnyOrder("Accept", "Mcp-Session-Id");
    assertThat(replaced.getContentLength()).isEqualTo(4);
    assertThat(replaced.getContentLengthLong()).isEqualTo(4L);
    assertThat(replaced.getReader().readLine()).isEqualTo("body");

    final ServletInputStream in = replaced.getInputStream();
    assertThat(in.isReady()).isTrue();
    assertThat(in.isFinished()).isFalse();
    assertThat(in.read()).isEqualTo('b');
    assertThat(in.readAllBytes()).hasSize(3);
    assertThat(in.isFinished()).isTrue();
    assertThatThrownBy(() -> in.setReadListener(null))
        .isInstanceOf(UnsupportedOperationException.class);

    final SessionRequest none = new SessionRequest(raw, null, null);
    assertThat(none.getHeader("Mcp-Session-Id")).isNull();
    assertThat(Collections.list(none.getHeaders("Mcp-Session-Id"))).isEmpty();
    assertThat(Collections.list(none.getHeaderNames())).containsExactly("Accept");
    assertThat(none.getContentLength()).isEqualTo(8);
    assertThat(none.getContentLengthLong()).isEqualTo(8L);
    assertThat(new String(none.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
        .isEqualTo("original");
  }

  @Test
  void sessionRequestReaderWithoutReplacementIsTheOriginal() throws Exception {
    final MockHttpServletRequest raw = new MockHttpServletRequest("POST", "/mcp");
    raw.setContent("abc".getBytes(StandardCharsets.UTF_8));
    assertThat(new SessionRequest(raw, "s", null).getReader().readLine()).isEqualTo("abc");
  }

  @Test
  void sessionRequestReaderWithoutReplacementKeepsTheRequestCharset() throws Exception {
    final MockHttpServletRequest raw = new MockHttpServletRequest("POST", "/mcp");
    raw.setCharacterEncoding("UTF-16");
    raw.setContent("abc".getBytes(StandardCharsets.UTF_16));
    assertThat(new SessionRequest(raw, "s", null).getReader().readLine()).isEqualTo("abc");
  }

  @Test
  void oversizedBodyUnderRecoveryIs413() throws Exception {
    final McpService service = new McpService(new TestTools(), List.of(), true);
    try {
      final MockHttpServletRequest request = new MockHttpServletRequest("POST", "/mcp");
      request.addHeader("Mcp-Session-Id", "s");
      request.setContent(new byte[McpService.MAX_BODY_BYTES + 1]);
      final MockHttpServletResponse response = new MockHttpServletResponse();
      service.handle(request, response);
      assertThat(response.getStatus()).isEqualTo(413);
      assertThat(response.getContentAsString()).contains("Request body too large");
    } finally {
      service.close();
    }
  }
}
