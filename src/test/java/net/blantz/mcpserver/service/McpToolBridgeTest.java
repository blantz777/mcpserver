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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import net.blantz.mcp.api.ToolErrors;
import net.blantz.mcpserver.config.McpToolProvider;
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
          public List<net.blantz.mcp.api.ToolDefinition> toolDefinitions() {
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

  @Test
  void aToolsEffectReachesTheSdkAsAnnotations() {
    net.blantz.mcpserver.config.McpToolProvider.TOOL_CATALOG_CACHE.clear();
    final net.blantz.mcpserver.config.McpToolProvider provider =
        () ->
            List.of(
                net.blantz.mcp.api.ToolDefinition.of(
                        "wipe", "Deletes.", List.of(), p -> false, (a, k) -> TestTools.text("x"))
                    .withEffect(net.blantz.mcp.api.ToolEffect.DESTROYS));
    try {
      final McpSchema.Tool tool =
          new McpToolBridge(provider, "mcp:").toolSpecifications().getFirst().tool();
      assertThat(tool.annotations().readOnlyHint()).isFalse();
      assertThat(tool.annotations().destructiveHint()).isTrue();
    } finally {
      net.blantz.mcpserver.config.McpToolProvider.TOOL_CATALOG_CACHE.clear();
    }
  }

  /** A provider whose tool list changes, as an MCP server that connects late makes it. */
  static final class ChangingTools implements net.blantz.mcpserver.config.McpToolProvider {
    volatile List<String> names = List.of("a", "b");
    volatile String prefix = "Tool ";
    volatile String renamed = "";

    @Override
    public List<net.blantz.mcp.api.ToolDefinition> toolDefinitions() {
      return names.stream()
          .map(
              n ->
                  net.blantz.mcp.api.ToolDefinition.of(
                      n,
                      (n.equals(renamed) ? "Now: " : prefix) + n,
                      List.of(),
                      p -> false,
                      (args, key) -> TestTools.text(n)))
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

  /** TestTools that records how the progress sink is bound and cleared. */
  static final class ProgressRecordingTools extends TestTools {
    final List<String> bindings = new ArrayList<>();

    @Override
    public void onToolCallProgress(final Consumer<String> sink) {
      bindings.add(sink == null ? "clear" : "bind");
      super.onToolCallProgress(sink);
    }
  }

  @Test
  void theProgressSinkIsBoundAndClearedOnlyForAClientToken() {
    final ProgressRecordingTools tools = new ProgressRecordingTools();
    final McpToolBridge bridge = new McpToolBridge(tools, "mcp:");
    bridge.callTool(exchange(), McpSchema.CallToolRequest.builder().name("slow").build());
    assertThat(tools.bindings).isEmpty();

    bridge.callTool(
        exchange(),
        McpSchema.CallToolRequest.builder().name("slow").meta(Map.of("progressToken", 1)).build());
    assertThat(tools.bindings).containsExactly("bind", "clear");
  }

  @Test
  void aPromptWithoutArgumentsGetsAnEmptyObject() {
    final McpSchema.GetPromptResult prompt =
        new McpToolBridge(new TestTools(), "mcp:")
            .getPrompt(exchange(), new McpSchema.GetPromptRequest("echo", null));
    assertThat(((McpSchema.TextContent) prompt.messages().getFirst().content()).text())
        .isEqualTo("Use echo: ");
  }

  @Test
  void syncLeavesUnchangedPromptsRegisteredAsTheyAre() {
    // Re-registering a prompt makes the SDK log "Replace existing Prompt" on every refresh.
    final ChangingTools provider = new ChangingTools();
    final McpToolBridge bridge = new McpToolBridge(provider, "mcp:");
    final McpSyncServer server =
        bridge.build(McpServer.sync(new StdioTransportProvider(McpToolBridge.JSON, System.err)));
    try {
      final Map<String, McpSchema.Prompt> before = byName(server.listPrompts());
      provider.names = List.of("a", "b", "c");
      assertThat(bridge.sync(server)).containsExactly("+c");
      final Map<String, McpSchema.Prompt> after = byName(server.listPrompts());
      assertThat(after).containsOnlyKeys("a", "b", "c");
      assertThat(after.get("a")).isSameAs(before.get("a"));
      assertThat(after.get("b")).isSameAs(before.get("b"));
    } finally {
      server.closeGracefully();
    }
  }

  @Test
  void syncReplacesThePromptOfAChangedToolOnly() {
    // mcpserver#1: a changed tool's slash-command prompt kept the old description.
    final ChangingTools provider = new ChangingTools();
    final McpToolBridge bridge = new McpToolBridge(provider, "mcp:");
    final McpSyncServer server =
        bridge.build(McpServer.sync(new StdioTransportProvider(McpToolBridge.JSON, System.err)));
    try {
      final Map<String, McpSchema.Prompt> before = byName(server.listPrompts());
      provider.renamed = "a";
      assertThat(bridge.sync(server)).containsExactly("~a");
      final Map<String, McpSchema.Prompt> after = byName(server.listPrompts());
      assertThat(after).containsOnlyKeys("a", "b");
      assertThat(after.get("a").description()).isEqualTo("Now: a");
      assertThat(after.get("b")).isSameAs(before.get("b"));
      assertThat(bridge.sync(server)).isEmpty();
      assertThat(byName(server.listPrompts()).get("a")).isSameAs(after.get("a"));
    } finally {
      server.closeGracefully();
    }
  }

  private static Map<String, McpSchema.Prompt> byName(final List<McpSchema.Prompt> prompts) {
    final Map<String, McpSchema.Prompt> map = new java.util.HashMap<>();
    prompts.forEach(p -> map.put(p.name(), p));
    return map;
  }

  @Test
  void toolsCalledWithoutArgumentsGetAnEmptyObjectNode() {
    final List<JsonNode> seen = new ArrayList<>();
    final TestTools tools =
        new TestTools() {
          @Override
          public ArrayNode dispatchToolCall(
              final String name, final JsonNode arguments, final String memoryKey)
              throws Exception {
            seen.add(arguments);
            return super.dispatchToolCall(name, arguments, memoryKey);
          }
        };
    new McpToolBridge(tools, "mcp:")
        .callTool(exchange(), McpSchema.CallToolRequest.builder().name("echo").build());
    assertThat(seen)
        .singleElement()
        .satisfies(
            args -> {
              assertThat(args.isObject()).isTrue();
              assertThat(args.isEmpty()).isTrue();
            });
  }
}
