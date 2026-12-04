package com.lantz.mcpserver.service;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;

/**
 * Response wrapper that keeps everything the SDK writes to itself, so that session recovery can run
 * an internal {@code initialize} without touching the client's response.
 */
final class CapturingResponse extends HttpServletResponseWrapper {

  private final Map<String, String> headers = new ConcurrentHashMap<>();
  private final StringWriter body = new StringWriter();
  private final PrintWriter writer = new PrintWriter(body);
  private int status = SC_OK;

  /**
   * Wraps a response, which is never written to.
   *
   * @param response the client's response
   */
  CapturingResponse(final HttpServletResponse response) {
    super(response);
  }

  @Override
  public void setStatus(final int code) {
    status = code;
  }

  @Override
  public int getStatus() {
    return status;
  }

  @Override
  public void sendError(final int code) {
    status = code;
  }

  @Override
  public void sendError(final int code, final String message) {
    status = code;
  }

  @Override
  public void setHeader(final String name, final String value) {
    headers.put(name.toLowerCase(Locale.ROOT), value);
  }

  @Override
  public void addHeader(final String name, final String value) {
    setHeader(name, value);
  }

  @Override
  public @Nullable String getHeader(final String name) {
    return headers.get(name.toLowerCase(Locale.ROOT));
  }

  @Override
  public void setContentType(final String type) {
    // captured responses have no content type of interest
  }

  @Override
  public void setCharacterEncoding(final String charset) {
    // captured responses have no encoding of interest
  }

  @Override
  public PrintWriter getWriter() {
    return writer;
  }

  /**
   * Returns what was written. The writer has no buffer of its own (a {@link PrintWriter} over a
   * {@link StringWriter} writes straight through), so nothing needs flushing first.
   *
   * @return the captured body text
   */
  String body() {
    return body.toString();
  }
}
