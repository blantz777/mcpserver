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

import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.Writer;
import java.time.Duration;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.jspecify.annotations.Nullable;

/**
 * Response wrapper that keeps an SDK-written SSE response stream alive.
 *
 * <p>The SDK's Streamable HTTP transport answers every JSON-RPC request with an SSE stream but only
 * writes to it when it has a message, so a long-running {@code tools/call} would leave the response
 * uncommitted (no headers) and silent until the tool finishes — long enough for client read or
 * header timeouts. When the SDK asks for the writer of a {@code text/event-stream} response, this
 * wrapper immediately writes an SSE comment ({@code : stream-start}) to commit the headers, then
 * writes {@code : keepalive} comments at a fixed interval until {@link #stopKeepAlive()}.
 *
 * <p>Comments are only ever written between SSE events: {@link EventBoundaryWriter} tracks whether
 * the last character written completed an event (a blank line), so a comment never lands inside an
 * event the SDK is writing line by line. SSE parsers ignore comment lines.
 */
final class SseKeepAliveResponse extends HttpServletResponseWrapper {

  private final ScheduledExecutorService scheduler;
  private final Duration interval;
  private final Object lock = new Object();
  private @Nullable PrintWriter writer;
  private @Nullable ScheduledFuture<?> keepAlive;

  /**
   * Wraps a response.
   *
   * @param response the container response
   * @param scheduler the scheduler that runs the keepalive task
   * @param interval the time between keepalive comments
   */
  SseKeepAliveResponse(
      final HttpServletResponse response,
      final ScheduledExecutorService scheduler,
      final Duration interval) {
    super(response);
    this.scheduler = scheduler;
    this.interval = interval;
  }

  @Override
  public PrintWriter getWriter() throws IOException {
    synchronized (lock) {
      if (writer == null) {
        final PrintWriter target = super.getWriter();
        final String contentType = getContentType();
        if (contentType != null && contentType.startsWith("text/event-stream")) {
          final EventBoundaryWriter events = new EventBoundaryWriter(target);
          writer = new PrintWriter(events);
          events.comment("stream-start");
          final long millis = interval.toMillis();
          keepAlive =
              scheduler.scheduleAtFixedRate(
                  () -> events.comment("keepalive"), millis, millis, TimeUnit.MILLISECONDS);
        } else {
          writer = target;
        }
      }
      return writer;
    }
  }

  /** Stops the keepalive comments; called once the SDK has finished the response. */
  void stopKeepAlive() {
    synchronized (lock) {
      if (keepAlive != null) {
        keepAlive.cancel(false);
      }
    }
  }

  /**
   * Writer that remembers whether the output currently sits between two SSE events, and that
   * reports a broken connection from its target as an {@link IOException} on {@link #flush()} (so
   * the wrapping {@link PrintWriter#checkError()} — which the SDK uses to detect a gone client —
   * still sees it). All methods synchronize on {@link Writer#lock} (this writer), the same monitor
   * the wrapping {@link PrintWriter} uses.
   */
  static final class EventBoundaryWriter extends Writer {

    private final PrintWriter target;
    private char last;
    private char beforeLast;
    private boolean betweenEvents = true;

    EventBoundaryWriter(final PrintWriter target) {
      super();
      this.target = target;
    }

    @Override
    public void write(final char[] cbuf, final int off, final int len) {
      synchronized (lock) {
        target.write(cbuf, off, len);
        for (int i = off; i < off + len; i++) {
          beforeLast = last;
          last = cbuf[i];
        }
        if (len > 0) {
          betweenEvents = last == '\n' && beforeLast == '\n';
        }
      }
    }

    @Override
    public void flush() throws IOException {
      synchronized (lock) {
        if (target.checkError()) { // checkError() flushes the target
          throw new IOException("Client disconnected");
        }
      }
    }

    @Override
    public void close() {
      synchronized (lock) {
        target.close();
      }
    }

    /** Writes an SSE comment, but only between events; errors are left for the SDK to detect. */
    void comment(final String text) {
      synchronized (lock) {
        if (betweenEvents) {
          target.write(": " + text + "\n\n");
          target.flush();
        }
      }
    }
  }
}
