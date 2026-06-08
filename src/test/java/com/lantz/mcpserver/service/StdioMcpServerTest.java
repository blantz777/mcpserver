package com.lantz.mcpserver.service;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.mcpserver.config.McpToolProvider;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class StdioMcpServerTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  @Mock private McpToolProvider toolProvider;
  private StdioMcpServer server;

  @BeforeEach
  void setUp() {
    // buildInitializeResult and its helpers are default interface methods.
    // Mockito returns null for those unless told to call the real implementation.
    lenient().when(toolProvider.mcpServerName()).thenCallRealMethod();
    lenient().when(toolProvider.mcpServerVersion()).thenCallRealMethod();
    lenient().when(toolProvider.buildInitializeResult(any())).thenCallRealMethod();
    server = new StdioMcpServer(toolProvider);
  }

  @AfterEach
  void clearCache() {
    McpToolProvider.TOOL_CATALOG_CACHE.clear();
  }

  // ── initialize ────────────────────────────────────────────────────────────

  @Test
  void initialize_returnsProtocolVersion() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"initialize",
                 "params":{"clientInfo":{"name":"test"}}}""");
    assertThat(resp).contains("2024-11-05");
  }

  @Test
  void initialize_returnsServerInfo() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}""");
    assertThat(resp).contains("mcp-server");
  }

  @Test
  void initialize_wrapsInJsonRpc() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":42,"method":"initialize","params":{}}""");
    assertAll(
        () -> assertThat(resp).contains("\"jsonrpc\":\"2.0\""),
        () -> assertThat(resp).contains("\"id\":42"),
        () -> assertThat(resp).contains("\"result\""));
  }

  // ── ping ──────────────────────────────────────────────────────────────────

  @Test
  void ping_returnsEmptyResult() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":99,"method":"ping"}""");
    assertThat(resp).contains("\"result\":{}");
  }

  // ── notifications (no id) ─────────────────────────────────────────────────

  @Test
  void notification_missingId_returnsNull() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","method":"notifications/initialized"}""");
    assertThat(resp).isNull();
  }

  @Test
  void notification_nullId_returnsNull() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","method":"notifications/foo","id":null}""");
    assertThat(resp).isNull();
  }

  // ── tools/list ────────────────────────────────────────────────────────────

  @Test
  void toolsList_delegatesToProvider() {
    var toolInfo = F.objectNode();
    toolInfo.putArray("tools").add(F.objectNode().put("name", "t").put("description", "d"));
    when(toolProvider.getToolInfo()).thenReturn(toolInfo);

    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}""");
    assertAll(
        () -> assertThat(resp).contains("\"name\":\"t\""),
        () -> verify(toolProvider).getToolInfo());
  }

  // ── tools/call — success ──────────────────────────────────────────────────

  @Test
  void toolsCall_success_returnsIsErrorFalse() throws Exception {
    var content = F.arrayNode().add(F.objectNode().put("type", "text").put("text", "result!"));
    when(toolProvider.dispatchToolCall(eq("my_tool"), any(), anyString())).thenReturn(content);

    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"my_tool","arguments":{"x":"y"}}}""");
    assertAll(
        () -> assertThat(resp).contains("\"isError\":false"),
        () -> assertThat(resp).contains("result!"));
  }

  @Test
  void toolsCall_usesGeneratedMemoryKey() throws Exception {
    String[] capturedKey = {null};
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenAnswer(
            inv -> {
              capturedKey[0] = inv.getArgument(2);
              return F.arrayNode();
            });

    server.handle(
        """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"t","arguments":{}}}""");
    assertThat(capturedKey[0]).startsWith("stdio:");
  }

  // ── tools/call — failure ──────────────────────────────────────────────────

  @Test
  void toolsCall_toolThrows_returnsIsErrorTrue() throws Exception {
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenThrow(new RuntimeException("boom"));

    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"bad","arguments":{}}}""");
    assertAll(
        () -> assertThat(resp).contains("\"isError\":true"),
        () -> assertThat(resp).contains("boom"));
  }

  // ── unknown method → error ────────────────────────────────────────────────

  @Test
  void unknownMethod_returnsErrorCode32601() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"no_such_method"}""");
    assertAll(
        () -> assertThat(resp).contains("-32601"),
        () -> assertThat(resp).contains("no_such_method"));
  }

  @Test
  void unknownMethod_hasErrorFieldNotResult() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":"x","method":"bad"}""");
    assertAll(
        () -> assertThat(resp).contains("\"error\""),
        () -> assertThat(resp).doesNotContain("\"result\""));
  }

  // ── malformed JSON ────────────────────────────────────────────────────────

  @Test
  void malformedJson_returnsNull() {
    String resp = server.handle("{not valid json}}}");
    assertThat(resp).isNull();
  }

  // ── ID types ──────────────────────────────────────────────────────────────

  @Test
  void numericId_preservedInResponse() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":7,"method":"ping"}""");
    assertThat(resp).contains("\"id\":7");
  }

  @Test
  void stringId_preservedInResponse() {
    String resp =
        server.handle(
            """
                {"jsonrpc":"2.0","id":"abc","method":"ping"}""");
    assertThat(resp).contains("\"id\":\"abc\"");
  }

  // ── run() method via stdin simulation ─────────────────────────────────────

  @Test
  void run_processesInputAndWritesToOutput() {
    // Provide two messages via a piped input stream
    String input =
        """
                    {"jsonrpc":"2.0","id":1,"method":"ping"}
                    {"jsonrpc":"2.0","id":2,"method":"ping"}
                    """;

    java.io.InputStream originalIn = System.in;
    java.io.PrintStream originalOut = System.out;
    try {
      var baos = new java.io.ByteArrayOutputStream();
      System.setIn(new java.io.ByteArrayInputStream(input.getBytes()));
      System.setOut(new java.io.PrintStream(baos));

      server.run(); // returns when stdin is exhausted

      String output = baos.toString();
      assertAll(
          () -> assertThat(output).contains("\"id\":1"),
          () -> assertThat(output).contains("\"id\":2"));
    } finally {
      System.setIn(originalIn);
      System.setOut(originalOut);
    }
  }

  @Test
  void run_skipsBlankLines() {
    String input = "\n\n{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}\n\n";
    java.io.InputStream originalIn = System.in;
    java.io.PrintStream originalOut = System.out;
    try {
      var baos = new java.io.ByteArrayOutputStream();
      System.setIn(new java.io.ByteArrayInputStream(input.getBytes()));
      System.setOut(new java.io.PrintStream(baos));
      server.run();
      assertThat(baos.toString()).contains("\"result\"");
    } finally {
      System.setIn(originalIn);
      System.setOut(originalOut);
    }
  }

  @Test
  void run_nullResponseNotWrittenToOutput() {
    // Notifications (no id) → handle() returns null → the out.println branch is NOT taken
    String input = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}\n";
    java.io.InputStream originalIn = System.in;
    java.io.PrintStream originalOut = System.out;
    try {
      var baos = new java.io.ByteArrayOutputStream();
      System.setIn(new java.io.ByteArrayInputStream(input.getBytes()));
      System.setOut(new java.io.PrintStream(baos));
      server.run();
      // Notification produces no JSON-RPC response — covers the response==null branch
      assertThat(baos.toString()).doesNotContain("\"result\"").doesNotContain("\"error\"");
    } finally {
      System.setIn(originalIn);
      System.setOut(originalOut);
    }
  }

  @Test
  void run_catchesIOExceptionFromBrokenInputStream() {
    java.io.InputStream originalIn = System.in;
    java.io.PrintStream originalOut = System.out;
    try {
      System.setIn(
          new java.io.InputStream() {
            @Override
            public int read() throws java.io.IOException {
              throw new java.io.IOException("simulated read error");
            }
          });
      System.setOut(new java.io.PrintStream(new java.io.ByteArrayOutputStream()));
      // Should NOT throw — catch block logs and swallows the exception
      assertThat(server).isNotNull();
      server.run(); // covers the catch(Exception e) block at L64-65
    } finally {
      System.setIn(originalIn);
      System.setOut(originalOut);
    }
  }

  // ── constructor ───────────────────────────────────────────────────────────

  @Test
  void constructor_acceptsToolProvider() {
    assertThat(new StdioMcpServer(toolProvider)).isNotNull();
  }

  // ── real McpToolProvider integration ─────────────────────────────────────

  @Test
  void realProvider_toolsList_returnsCorrectSchema() {
    ToolDefinition tool =
        ToolDefinition.of(
            "echo",
            "Echoes input.",
            List.of(new ToolParameter("text", "Text to echo.")),
            p -> p.contains("echo"),
            (args, key) ->
                F.arrayNode()
                    .add(
                        F.objectNode()
                            .put("type", "text")
                            .put("text", args.path("text").asText())));
    StdioMcpServer real = new StdioMcpServer(() -> List.of(tool));

    String resp = real.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
    assertAll(
        () -> assertThat(resp).contains("\"name\":\"echo\""),
        () -> assertThat(resp).contains("\"text\""));
  }
}
