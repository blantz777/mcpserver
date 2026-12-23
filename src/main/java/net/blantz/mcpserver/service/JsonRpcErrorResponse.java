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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/**
 * Response wrapper that turns every transport-level error of the SDK into a small JSON-RPC error.
 *
 * <p>The SDK reports HTTP-level failures either with {@code sendError} (which a Spring Boot app
 * renders as its own error page) or by writing a Jackson-serialized {@code McpError} — a Java
 * exception, stack trace included. This wrapper holds back any response whose status is 4xx/5xx
 * and, in {@link #finish()}, writes {@code {"jsonrpc":"2.0","id":null,"error":{"code":..,
 * "message":..}}} with the same HTTP status instead. Successful responses pass straight through.
 * Because nothing is committed for an error until {@link #finish()}, the caller can also inspect
 * {@link #errorStatus()} and retry the request on a reset response.
 */
final class JsonRpcErrorResponse extends HttpServletResponseWrapper {

  /** JSON-RPC code used for an unknown session (same as the TypeScript SDK server). */
  static final int SESSION_NOT_FOUND = -32001;

  /** JSON-RPC code for server-defined transport errors. */
  static final int SERVER_ERROR = -32000;

  private int errorStatus;
  private @Nullable StringWriter buffer;
  private @Nullable PrintWriter bufferWriter;

  /**
   * Wraps a response.
   *
   * @param response the response errors are finally written to
   */
  JsonRpcErrorResponse(final HttpServletResponse response) {
    super(response);
  }

  @Override
  public void setStatus(final int code) {
    if (code >= SC_BAD_REQUEST) {
      errorStatus = code;
    } else {
      super.setStatus(code);
    }
  }

  @Override
  public int getStatus() {
    return errorStatus == 0 ? super.getStatus() : errorStatus;
  }

  @Override
  public void sendError(final int code) {
    errorStatus = code;
  }

  @Override
  public void sendError(final int code, final String message) {
    errorStatus = code;
  }

  @Override
  public PrintWriter getWriter() throws IOException {
    final PrintWriter writer;
    if (errorStatus == 0) {
      writer = super.getWriter();
    } else {
      if (bufferWriter == null) {
        buffer = new StringWriter();
        bufferWriter = new PrintWriter(buffer);
      }
      writer = bufferWriter;
    }
    return writer;
  }

  /**
   * Returns the HTTP error status the SDK chose, or {@code 0} if the response is not an error.
   *
   * @return the 4xx/5xx status, or {@code 0}
   */
  int errorStatus() {
    return errorStatus;
  }

  /**
   * Writes the held-back error, if any, as a JSON-RPC error object.
   *
   * @throws IOException if writing fails
   */
  void finish() throws IOException {
    if (errorStatus != 0) {
      final String sdkMessage = buffer == null ? null : sdkMessage(buffer.toString());
      final byte[] body = errorBody(errorStatus, sdkMessage).getBytes(StandardCharsets.UTF_8);
      final HttpServletResponse target = (HttpServletResponse) getResponse();
      target.setStatus(errorStatus);
      target.setContentType("application/json");
      target.setCharacterEncoding(StandardCharsets.UTF_8);
      target.setContentLength(body.length);
      target.getOutputStream().write(body);
      target.flushBuffer();
    }
  }

  /** The {@code jsonRpcError.message} of a serialized {@code McpError}, or {@code null}. */
  private static @Nullable String sdkMessage(final String sdkBody) {
    JsonNode text;
    try {
      text = McpToolBridge.MAPPER.readTree(sdkBody).path("jsonRpcError").path("message");
    } catch (IOException e) {
      text = McpToolBridge.MAPPER.missingNode(); // not JSON: use the status-derived message
    }
    return text.isTextual() ? text.asText() : null;
  }

  /**
   * Builds the JSON-RPC error body for an HTTP error status. Only fixed texts and the SDK's own
   * short validation messages for 400 are used, never exception details or client-supplied ids.
   *
   * @param status the HTTP status
   * @param sdkMessage the SDK's {@code jsonRpcError.message}, or {@code null}
   * @return the JSON text
   */
  static String errorBody(final int status, final @Nullable String sdkMessage) {
    final int code;
    final String message;
    switch (status) {
      case SC_BAD_REQUEST -> {
        if (sdkMessage == null || sdkMessage.startsWith("Invalid message format")) {
          code = -32700;
          message = "Parse error";
        } else {
          code = -32600;
          message = "Bad Request: " + sdkMessage;
        }
      }
      case SC_FORBIDDEN -> {
        code = SERVER_ERROR;
        message = "Forbidden: Origin not allowed";
      }
      case SC_NOT_FOUND -> {
        code = SESSION_NOT_FOUND;
        message = "Session not found";
      }
      case SC_REQUEST_ENTITY_TOO_LARGE -> {
        code = -32600;
        message = "Request body too large";
      }
      case SC_UNSUPPORTED_MEDIA_TYPE -> {
        code = -32600;
        message = "Unsupported Media Type: Content-Type must be application/json";
      }
      case SC_SERVICE_UNAVAILABLE -> {
        code = SERVER_ERROR;
        message = "Server is shutting down";
      }
      default -> {
        code = -32603;
        message = "Internal error";
      }
    }
    final ObjectNode body = McpToolBridge.MAPPER.createObjectNode().put("jsonrpc", "2.0");
    body.putObject("error").put("code", code).put("message", message);
    body.putNull("id");
    return body.toString();
  }
}
