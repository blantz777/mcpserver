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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class StdioMcpServerTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static final String INITIALIZE =
      "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
          + "\"protocolVersion\":\"2024-11-05\",\"capabilities\":{},"
          + "\"clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}}";
  private static final String INITIALIZED =
      "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}";

  /** Runs the server over the given input lines and returns the output messages. */
  private static List<JsonNode> run(final TestTools tools, final String... lines)
      throws IOException {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final InputStream in =
        new ByteArrayInputStream(
            (String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
    new StdioMcpServer(tools, in, out).run();
    final List<JsonNode> messages = new ArrayList<>();
    for (final String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
      if (!line.isBlank()) {
        messages.add(MAPPER.readTree(line));
      }
    }
    return messages;
  }

  private static List<JsonNode> run(final String... lines) throws IOException {
    return run(new TestTools(), lines);
  }

  @Test
  void initializeNegotiatesVersionAndAdvertisesImplementedCapabilities() throws IOException {
    final List<JsonNode> out = run(INITIALIZE);
    assertThat(out).hasSize(1);
    final JsonNode result = out.getFirst().path("result");
    assertThat(out.getFirst().path("id").asInt()).isEqualTo(1);
    assertThat(result.path("protocolVersion").asText()).isEqualTo("2024-11-05");
    assertThat(result.path("serverInfo").path("name").asText()).isEqualTo("test-server");
    final List<String> caps = new ArrayList<>();
    result.path("capabilities").fieldNames().forEachRemaining(caps::add);
    assertThat(caps).containsExactlyInAnyOrder("tools", "prompts", "logging");
  }

  @Test
  void handlesToolsPromptsAndPingInOrder() throws IOException {
    final TestTools tools = new TestTools();
    final List<JsonNode> out =
        run(
            tools,
            INITIALIZE,
            INITIALIZED,
            "",
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"echo\","
                + "\"arguments\":{\"text\":\"hi\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"fail\"}}",
            "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"prompts/list\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"prompts/get\",\"params\":{\"name\":\"echo\","
                + "\"arguments\":{\"text\":\"x\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}",
            "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"no/such\"}");

    assertThat(out).extracting(n -> n.path("id").asInt()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8);
    final JsonNode add = out.get(1).path("result").path("tools").get(1);
    assertThat(add.path("inputSchema").path("properties").path("a").path("type").asText())
        .isEqualTo("integer");
    assertThat(out.get(2).path("result").path("content").get(0).path("text").asText())
        .isEqualTo("echo: hi");
    assertThat(out.get(2).path("result").path("isError").asBoolean()).isFalse();
    assertThat(out.get(3).path("result").path("isError").asBoolean()).isTrue();
    assertThat(out.get(4).path("result").path("prompts").size()).isEqualTo(5);
    assertThat(
            out.get(5).path("result").path("messages").get(0).path("content").path("text").asText())
        .isEqualTo("Use echo: x");
    assertThat(out.get(6).has("result")).isTrue();
    assertThat(out.get(7).path("error").path("code").asInt()).isEqualTo(-32601);
    assertThat(tools.memoryKeys).singleElement().asString().startsWith("stdio:");
  }

  @Test
  void malformedLineIsAParseErrorAndProcessingContinues() throws IOException {
    final List<JsonNode> out = run("not json", "{\"no\":\"method\"}", INITIALIZE);
    assertThat(out).hasSize(3);
    assertThat(out.get(0).path("error").path("code").asInt()).isEqualTo(-32700);
    assertThat(out.get(0).path("id").isNull()).isTrue();
    assertThat(out.get(1).path("error").path("code").asInt()).isEqualTo(-32700);
    assertThat(out.get(2).path("id").asInt()).isEqualTo(1);
  }

  @Test
  void outputFailureEndsTheRunWithoutThrowing() {
    final OutputStream broken =
        new OutputStream() {
          @Override
          public void write(final int b) throws IOException {
            throw new IOException("closed");
          }
        };
    final InputStream in =
        new ByteArrayInputStream((INITIALIZE + "\nnot json\n").getBytes(StandardCharsets.UTF_8));
    final StdioMcpServer server = new StdioMcpServer(new TestTools(), in, broken);
    server.run(); // a failed response is logged, a failed parse-error write ends the run
    assertThat(server).isNotNull();
  }

  @Test
  void readFailureEndsTheRun() {
    final InputStream failing =
        new InputStream() {
          @Override
          public int read() throws IOException {
            throw new IOException("stdin gone");
          }
        };
    final StdioMcpServer server =
        new StdioMcpServer(new TestTools(), failing, new ByteArrayOutputStream());
    server.run();
    assertThat(server).isNotNull();
  }

  @Test
  void defaultConstructorUsesSystemStreams() {
    assertThat(new StdioMcpServer(new TestTools())).isNotNull();
  }

  @Test
  void instructionsAreSentOnlyWhenTheProviderHasThem() throws IOException {
    assertThat(run(INITIALIZE).getFirst().path("result").has("instructions")).isFalse();

    final TestTools withInstructions =
        new TestTools() {
          @Override
          public ObjectNode buildInitializeResult(final JsonNode requestBody) {
            return super.buildInitializeResult(requestBody).put("instructions", "Use the tools.");
          }
        };
    assertThat(
            run(withInstructions, INITIALIZE)
                .getFirst()
                .path("result")
                .path("instructions")
                .asText())
        .isEqualTo("Use the tools.");
  }

  @Test
  void eachResponseIsFlushedBeforeTheNextLineIsRead() {
    // System.out buffers: a response that is not flushed never reaches a waiting client.
    final ByteArrayOutputStream sink = new ByteArrayOutputStream();
    final byte[] first = (INITIALIZE + "\n").getBytes(StandardCharsets.UTF_8);
    final AtomicReference<String> seenAtSecondRead = new AtomicReference<>();
    final InputStream in =
        new InputStream() {
          private boolean delivered;

          @Override
          public int read() {
            throw new UnsupportedOperationException();
          }

          @Override
          public int read(final byte[] buf, final int off, final int len) {
            if (delivered) {
              seenAtSecondRead.set(sink.toString(StandardCharsets.UTF_8));
              return -1;
            }
            delivered = true;
            System.arraycopy(first, 0, buf, off, first.length);
            return first.length;
          }
        };
    new StdioMcpServer(new TestTools(), in, new BufferedOutputStream(sink)).run();
    assertThat(seenAtSecondRead.get()).contains("\"id\":1").contains("protocolVersion");
  }

  @Test
  void notificationsToClientsAreWrittenAsLines() throws IOException {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();
    final StdioTransportProvider transport = new StdioTransportProvider(McpToolBridge.JSON, out);
    final McpSyncServer server =
        new McpToolBridge(new TestTools(), "stdio:")
            .build(McpServer.sync(transport).immediateExecution(true));
    try {
      transport.notifyClients("notifications/one", Map.of("n", 1)).block();
      transport.notifyClient("any", "notifications/two", Map.of("n", 2)).block();
    } finally {
      server.closeGracefully();
    }
    final String[] lines = out.toString(StandardCharsets.UTF_8).split("\n");
    assertThat(lines).hasSize(2);
    assertThat(MAPPER.readTree(lines[0]).path("method").asText()).isEqualTo("notifications/one");
    assertThat(MAPPER.readTree(lines[1]).path("params").path("n").asInt()).isEqualTo(2);
  }
}
