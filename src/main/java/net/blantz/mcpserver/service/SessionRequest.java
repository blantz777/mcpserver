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

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Request wrapper used by session recovery: replaces the {@code Mcp-Session-Id} header (or removes
 * it) and, optionally, the body, so that a request can be replayed to the SDK transport.
 */
final class SessionRequest extends HttpServletRequestWrapper {

  /** The session header name. */
  static final String SESSION_HEADER = "Mcp-Session-Id";

  private final @Nullable String sessionId;
  private final byte[] body;
  private final boolean replacesBody;

  /**
   * Wraps a request.
   *
   * @param request the original request
   * @param sessionId the session id to present, or {@code null} for no session header
   * @param body the body to present, or {@code null} to keep the original body
   */
  SessionRequest(
      final HttpServletRequest request,
      final @Nullable String sessionId,
      final byte @Nullable [] body) {
    super(request);
    this.sessionId = sessionId;
    this.replacesBody = body != null;
    this.body = body != null ? body.clone() : new byte[0];
  }

  private static boolean isSessionHeader(final String name) {
    return SESSION_HEADER.equalsIgnoreCase(name);
  }

  @Override
  public @Nullable String getHeader(final String name) {
    return isSessionHeader(name) ? sessionId : super.getHeader(name);
  }

  @Override
  public Enumeration<String> getHeaders(final String name) {
    final Enumeration<String> headers;
    if (isSessionHeader(name)) {
      headers =
          sessionId == null
              ? Collections.emptyEnumeration()
              : Collections.enumeration(List.of(sessionId));
    } else {
      headers = super.getHeaders(name);
    }
    return headers;
  }

  @Override
  public Enumeration<String> getHeaderNames() {
    final List<String> names = new ArrayList<>();
    for (final String name : Collections.list(super.getHeaderNames())) {
      if (!isSessionHeader(name)) {
        names.add(name);
      }
    }
    if (sessionId != null) {
      names.add(SESSION_HEADER);
    }
    return Collections.enumeration(names);
  }

  @Override
  public int getContentLength() {
    return replacesBody ? body.length : super.getContentLength();
  }

  @Override
  public long getContentLengthLong() {
    return replacesBody ? body.length : super.getContentLengthLong();
  }

  @Override
  public ServletInputStream getInputStream() throws IOException {
    return replacesBody ? new BodyStream(body) : super.getInputStream();
  }

  @Override
  public BufferedReader getReader() throws IOException {
    return replacesBody
        ? new BufferedReader(new InputStreamReader(getInputStream(), StandardCharsets.UTF_8))
        : super.getReader();
  }

  /** In-memory servlet input stream. */
  private static final class BodyStream extends ServletInputStream {

    private final ByteArrayInputStream bytes;

    BodyStream(final byte[] body) {
      super();
      this.bytes = new ByteArrayInputStream(body);
    }

    @Override
    public int read() {
      return bytes.read();
    }

    @Override
    public int read(final byte[] buf, final int off, final int len) {
      return bytes.read(buf, off, len);
    }

    @Override
    public boolean isFinished() {
      return bytes.available() == 0;
    }

    @Override
    public boolean isReady() {
      return true;
    }

    @Override
    public void setReadListener(final ReadListener readListener) {
      throw new UnsupportedOperationException("synchronous body only");
    }
  }
}
