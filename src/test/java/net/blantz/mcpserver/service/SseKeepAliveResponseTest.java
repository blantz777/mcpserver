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

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.Writer;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

class SseKeepAliveResponseTest {

  private static final ScheduledExecutorService SCHEDULER =
      Executors.newSingleThreadScheduledExecutor();

  @AfterAll
  static void shutdown() {
    SCHEDULER.shutdownNow();
  }

  @Test
  void sseResponseStartsWithACommentAndKeepsAlive() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final SseKeepAliveResponse response =
        new SseKeepAliveResponse(raw, SCHEDULER, Duration.ofMillis(20));
    response.setContentType("text/event-stream");

    final PrintWriter writer = response.getWriter();
    assertThat(response.getWriter()).isSameAs(writer);
    assertThat(raw.getContentAsString()).isEqualTo(": stream-start\n\n");

    Thread.sleep(150);
    response.stopKeepAlive();
    writer.write("event: message\ndata: {}\n\n");
    writer.flush();
    assertThat(writer.checkError()).isFalse();

    final String body = raw.getContentAsString();
    assertThat(body).contains(": keepalive\n\n").endsWith("event: message\ndata: {}\n\n");
    writer.close();
  }

  @Test
  void commentsAreHeldBackInsideAnEvent() {
    final StringWriter sink = new StringWriter();
    final SseKeepAliveResponse.EventBoundaryWriter events =
        new SseKeepAliveResponse.EventBoundaryWriter(new PrintWriter(sink));
    final PrintWriter writer = new PrintWriter(events);

    writer.write("id: 1\n");
    events.comment("keepalive"); // mid-event: suppressed
    writer.write("event: message\n");
    writer.write("");
    events.comment("keepalive"); // still mid-event
    writer.write("data: {}\n\n");
    events.comment("keepalive"); // between events: written
    writer.write("x");
    writer.write("\n");
    writer.write("\n");
    events.comment("end"); // single-char writes completing the blank line count too

    assertThat(sink.toString())
        .isEqualTo("id: 1\nevent: message\ndata: {}\n\n: keepalive\n\nx\n\n: end\n\n");
  }

  @Test
  void brokenTargetIsReportedThroughCheckError() {
    final Writer failing =
        new Writer() {
          @Override
          public void write(final char[] cbuf, final int off, final int len) throws IOException {
            throw new IOException("reset");
          }

          @Override
          public void flush() {}

          @Override
          public void close() {}
        };
    final SseKeepAliveResponse.EventBoundaryWriter events =
        new SseKeepAliveResponse.EventBoundaryWriter(new PrintWriter(failing));
    final PrintWriter writer = new PrintWriter(events);
    writer.write("data: x\n\n");
    assertThat(writer.checkError()).isTrue();
    assertThatThrownBy(events::flush).isInstanceOf(IOException.class);
  }

  @Test
  void nonSseResponseIsUntouched() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final SseKeepAliveResponse response =
        new SseKeepAliveResponse(raw, SCHEDULER, Duration.ofMillis(10));
    response.setContentType("application/json");
    response.getWriter().write("{}");
    response.stopKeepAlive();
    assertThat(raw.getContentAsString()).isEqualTo("{}");
  }

  @Test
  void responseWithoutContentTypeIsUntouched() throws Exception {
    final MockHttpServletResponse raw = new MockHttpServletResponse();
    final SseKeepAliveResponse response =
        new SseKeepAliveResponse(raw, SCHEDULER, Duration.ofMillis(10));
    response.getWriter().write("x");
    assertThat(raw.getContentAsString()).isEqualTo("x");
  }

  @Test
  void stopWithoutWriterIsANoOp() {
    final SseKeepAliveResponse response =
        new SseKeepAliveResponse(new MockHttpServletResponse(), SCHEDULER, Duration.ofMillis(10));
    response.stopKeepAlive();
    assertThat(response.getStatus()).isEqualTo(200);
  }
}
