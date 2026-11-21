package com.lantz.mcpserver.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.api.ToolErrors;
import com.lantz.mcpserver.config.McpToolProvider;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpToolBridgeTest {

  private static McpSyncServerExchange exchange() {
    final McpSyncServerExchange exchange = mock(McpSyncServerExchange.class);
    when(exchange.sessionId()).thenReturn("s-1");
    return exchange;
  }

  private static String text(final McpSchema.CallToolResult result) {
    return ((McpSchema.TextContent) result.content().getFirst()).text();
  }

  @Test
  void callToolPassesArgumentsAndSessionMemoryKey() {
    final TestTools tools = new TestTools();
    final McpSchema.CallToolResult result =
        new McpToolBridge(tools, "mcp:")
            .callTool(
                exchange(),
                McpSchema.CallToolRequest.builder()
                    .name("echo")
                    .arguments(Map.of("text", "x"))
                    .build());
    assertThat(result.isError()).isFalse();
    assertThat(text(result)).isEqualTo("echo: x");
    assertThat(tools.memoryKeys).containsExactly("mcp:s-1");
  }

  @Test
  void callToolWithoutArgumentsGetsAnEmptyObject() {
    final McpSchema.CallToolResult result =
        new McpToolBridge(new TestTools(), "mcp:")
            .callTool(exchange(), McpSchema.CallToolRequest.builder().name("echo").build());
    assertThat(text(result)).isEqualTo("echo: ");
  }

  @Test
  void progressIsSentForAClientTokenAndSendFailuresAreSwallowed() {
    final McpSyncServerExchange exchange = exchange();
    doThrow(new IllegalStateException("gone"))
        .when(exchange)
        .progressNotification(any(McpSchema.ProgressNotification.class));
    final McpSchema.CallToolResult result =
        new McpToolBridge(new TestTools(), "mcp:")
            .callTool(
                exchange,
                McpSchema.CallToolRequest.builder()
                    .name("slow")
                    .meta(Map.of("progressToken", 5))
                    .build());
    assertThat(result.isError()).isFalse();
    assertThat(text(result)).isEqualTo("done");
  }

  @Test
  void resultMapping() {
    assertThat(McpToolBridge.toCallToolResult(null, null).content()).isEmpty();
    assertThat(McpToolBridge.toCallToolResult(null, null).isError()).isFalse();

    final McpSchema.CallToolResult thrown = McpToolBridge.toCallToolResult(null, "bad");
    assertThat(thrown.isError()).isTrue();
    assertThat(text(thrown)).isEqualTo("Tool execution failed: bad");

    final McpSchema.CallToolResult flagged =
        McpToolBridge.toCallToolResult(ToolErrors.errorContent("relayed"), null);
    assertThat(flagged.isError()).isTrue();
    assertThat(text(flagged)).isEqualTo("relayed");

    final McpSchema.CallToolResult both =
        McpToolBridge.toCallToolResult(TestTools.text("partial"), "late");
    assertThat(both.isError()).isTrue();
    assertThat(text(both)).isEqualTo("partial");
  }

  @Test
  void invalidContentBecomesAnErrorResult() {
    final ArrayNode content = McpToolBridge.MAPPER.createArrayNode();
    content.addObject().put("type", "hologram");
    final McpSchema.CallToolResult result = McpToolBridge.toCallToolResult(content, null);
    assertThat(result.isError()).isTrue();
    assertThat(text(result)).startsWith("Tool returned invalid content:");
  }

  @Test
  void getPromptDelegatesAndMapsUnknownNamesToInvalidParams() {
    final McpToolBridge bridge = new McpToolBridge(new TestTools(), "mcp:");
    final McpSchema.GetPromptResult prompt =
        bridge.getPrompt(exchange(), new McpSchema.GetPromptRequest("echo", Map.of("text", "y")));
    assertThat(((McpSchema.TextContent) prompt.messages().getFirst().content()).text())
        .isEqualTo("Use echo: y");

    assertThatThrownBy(
            () -> bridge.getPrompt(exchange(), new McpSchema.GetPromptRequest("nope", null)))
        .isInstanceOfSatisfying(
            McpError.class,
            e -> {
              assertThat(e.getJsonRpcError().code()).isEqualTo(-32602);
              assertThat(e.getCause()).isInstanceOf(IllegalArgumentException.class);
            });
  }

  @Test
  void serverIdentityAndInstructionsComeFromBuildInitializeResult() {
    final McpToolProvider provider =
        new McpToolProvider() {
          @Override
          public List<com.lantz.mcp.api.ToolDefinition> toolDefinitions() {
            return List.of();
          }

          @Override
          public ObjectNode buildInitializeResult(final JsonNode requestBody) {
            final ObjectNode result = McpToolProvider.super.buildInitializeResult(requestBody);
            result.put("instructions", "Use the tools.");
            return result;
          }
        };
    final McpSyncServer server =
        new McpToolBridge(provider, "x:")
            .build(McpServer.sync(new StdioTransportProvider(McpToolBridge.JSON, System.err)));
    try {
      assertThat(server.getServerInfo().name()).isEqualTo("mcp-server");
      assertThat(server.getServerInfo().version()).isEqualTo("1.0.0");
      assertThat(server.getServerCapabilities().tools()).isNotNull();
      assertThat(server.getServerCapabilities().prompts()).isNotNull();
      assertThat(server.getServerCapabilities().resources()).isNull();
    } finally {
      server.closeGracefully();
    }
  }

  @Test
  void missingServerInfoFallsBackToProviderIdentity() {
    final TestTools provider =
        new TestTools() {
          @Override
          public ObjectNode buildInitializeResult(final JsonNode requestBody) {
            return McpToolBridge.MAPPER.createObjectNode();
          }
        };
    final McpSyncServer server =
        new McpToolBridge(provider, "x:")
            .build(McpServer.sync(new StdioTransportProvider(McpToolBridge.JSON, System.err)));
    try {
      assertThat(server.getServerInfo().name()).isEqualTo("test-server");
      assertThat(server.getServerInfo().version()).isEqualTo("9.9.9");
    } finally {
      server.closeGracefully();
    }
  }

  /** A provider whose tool list changes, as an MCP server that connects late makes it. */
  static final class ChangingTools implements com.lantz.mcpserver.config.McpToolProvider {
    volatile List<String> names = List.of("a", "b");
    volatile String prefix = "Tool ";

    @Override
    public List<com.lantz.mcp.api.ToolDefinition> toolDefinitions() {
      return names.stream()
          .map(
              n ->
                  com.lantz.mcp.api.ToolDefinition.of(
                      n, prefix + n, List.of(), p -> false, (args, key) -> TestTools.text(n)))
          .toList();
    }

    @Override
    public String mcpServerName() {
      return "changing";
    }

    @Override
    public String mcpServerVersion() {
      return "1";
    }
  }

  @Test
  void syncAddsNewToolsAndPrompts_andRemovesGoneOnes() {
    final ChangingTools provider = new ChangingTools();
    final McpToolBridge bridge = new McpToolBridge(provider, "mcp:");
    final McpSyncServer server =
        bridge.build(McpServer.sync(new StdioTransportProvider(McpToolBridge.JSON, System.err)));
    try {
      assertThat(bridge.sync(server)).isEmpty();

      provider.names = List.of("b", "c");
      assertThat(bridge.sync(server)).containsExactly("-a", "+c");
      assertThat(server.listTools())
          .extracting(McpSchema.Tool::name)
          .containsExactlyInAnyOrder("b", "c");
      assertThat(server.listPrompts())
          .extracting(McpSchema.Prompt::name)
          .containsExactlyInAnyOrder("b", "c");
      // The tools/list catalog is rebuilt too.
      assertThat(provider.getToolInfo().path("tools")).hasSize(2);
    } finally {
      server.closeGracefully();
    }
  }

  @Test
  void syncReplacesAToolWhoseDescriptionChanged() {
    // Ai-router#7: git-agent changed a tool's description; /mcp kept the old one.
    final ChangingTools provider = new ChangingTools();
    final McpToolBridge bridge = new McpToolBridge(provider, "mcp:");
    final McpSyncServer server =
        bridge.build(McpServer.sync(new StdioTransportProvider(McpToolBridge.JSON, System.err)));
    try {
      provider.prefix = "Now: ";
      assertThat(bridge.sync(server)).containsExactlyInAnyOrder("~a", "~b");
      assertThat(server.listTools())
          .extracting(McpSchema.Tool::description)
          .containsExactlyInAnyOrder("Now: a", "Now: b");
      assertThat(bridge.sync(server)).isEmpty();
    } finally {
      server.closeGracefully();
    }
  }

  @Test
  void refreshToolsOnTheServiceSyncsItsServer() {
    final ChangingTools provider = new ChangingTools();
    try (McpService service = new McpService(provider)) {
      provider.names = List.of("a", "b", "z");
      assertThat(service.refreshTools()).containsExactly("+z");
      assertThat(service.refreshTools()).isEmpty();
    }
  }
}
