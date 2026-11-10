package com.lantz.mcpserver.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.api.ToolErrors;
import com.lantz.mcpserver.config.McpToolProvider;
import io.modelcontextprotocol.json.McpJsonMapper;
import io.modelcontextprotocol.json.jackson2.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpServerFeatures.SyncPromptSpecification;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.McpSyncServerExchange;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Adapts a {@link McpToolProvider} to the official MCP Java SDK server.
 *
 * <p>Shared by both transports ({@link McpService} for Streamable HTTP, {@link StdioMcpServer} for
 * stdio) so that the tool catalog, prompt catalog, {@code tools/call} semantics ({@link ToolErrors}
 * → {@code isError: true}, thrown exception → {@code isError: true}) and progress reporting are
 * defined exactly once. The SDK owns everything else: JSON-RPC framing, the {@code initialize}
 * lifecycle, protocol-version negotiation, sessions and capability enforcement.
 *
 * <p>The provider's JSON views are the source of truth: tools come from {@link
 * McpToolProvider#getToolInfo()}, prompts from {@link McpToolProvider#getPromptInfo()}, prompt
 * bodies from {@link McpToolProvider#getPrompt}, and the server identity from {@link
 * McpToolProvider#buildInitializeResult}'s {@code serverInfo}/{@code instructions}, so overrides of
 * any of those keep working. Only {@code tools} and {@code prompts} are advertised as capabilities,
 * because those are the only features implemented.
 */
final class McpToolBridge {

  private static final Logger log = LoggerFactory.getLogger(McpToolBridge.class);

  /** Jackson 2 mapper shared by the bridge and the SDK (unknown wire fields are ignored). */
  static final ObjectMapper MAPPER =
      new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

  /** The SDK's view of {@link #MAPPER}. */
  static final McpJsonMapper JSON = new JacksonMcpJsonMapper(MAPPER);

  private final McpToolProvider tools;
  private final String memoryKeyPrefix;

  /**
   * Creates a bridge for one transport.
   *
   * @param tools the provider whose tools and prompts are exposed
   * @param memoryKeyPrefix prefix of the {@code memoryKey} passed to {@link
   *     McpToolProvider#dispatchToolCall} (followed by the MCP session id), e.g. {@code "mcp:"}
   */
  McpToolBridge(final McpToolProvider tools, final String memoryKeyPrefix) {
    this.tools = tools;
    this.memoryKeyPrefix = memoryKeyPrefix;
  }

  /**
   * Applies server identity, capabilities, tools and prompts to an SDK server specification and
   * builds the server.
   *
   * @param spec a fresh {@code McpServer.sync(transport)} specification
   * @return the built (running) server
   */
  McpSyncServer build(final McpServer.SyncSpecification<?> spec) {
    final ObjectNode init = tools.buildInitializeResult(MAPPER.createObjectNode());
    final JsonNode serverInfo = init.path("serverInfo");
    spec.serverInfo(
            serverInfo.path("name").asText(tools.mcpServerName()),
            serverInfo.path("version").asText(tools.mcpServerVersion()))
        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).prompts(false).build())
        // Arguments are passed to the tools as-is (as before the SDK migration): tools read them
        // leniently, and an LLM-produced "5" for an integer parameter must not be rejected.
        .validateToolInputs(false)
        // Warn rather than fail startup on a tool name outside the spec's recommended charset.
        .strictToolNameValidation(false)
        .tools(toolSpecifications())
        .prompts(promptSpecifications());
    final String instructions = init.path("instructions").asText("");
    if (!instructions.isBlank()) {
      spec.instructions(instructions);
    }
    return spec.build();
  }

  // ── Tools ─────────────────────────────────────────────────────────────────

  /** One SDK tool specification per entry of {@link McpToolProvider#getToolInfo()}. */
  List<SyncToolSpecification> toolSpecifications() {
    final List<SyncToolSpecification> specs = new ArrayList<>();
    for (final JsonNode node : tools.getToolInfo().path("tools")) {
      final McpSchema.Tool tool = MAPPER.convertValue(node, McpSchema.Tool.class);
      specs.add(SyncToolSpecification.builder().tool(tool).callHandler(this::callTool).build());
    }
    return specs;
  }

  /**
   * Handles one {@code tools/call}: dispatches to the provider, maps a thrown exception or a {@link
   * ToolErrors}-flagged block to {@code isError: true}, and wires {@code notifications/progress}
   * when the client supplied a {@code progressToken}.
   *
   * @param exchange the SDK exchange for the calling session
   * @param request the {@code tools/call} request
   * @return the tool result
   */
  McpSchema.CallToolResult callTool(
      final McpSyncServerExchange exchange, final McpSchema.CallToolRequest request) {
    final String toolName = request.name();
    final JsonNode arguments = toNode(request.arguments());
    final String memoryKey = memoryKeyPrefix + exchange.sessionId();
    final Object progressToken = request.progressToken();

    log.info("MCP tools/call tool='{}' session={}", toolName, exchange.sessionId());

    // Per the spec, progress may only be reported against a token the client supplied.
    if (progressToken != null) {
      tools.onToolCallProgress(progressSink(exchange, progressToken));
    }
    ArrayNode content = null;
    String errorMessage = null;
    try {
      content = tools.dispatchToolCall(toolName, arguments, memoryKey);
    } catch (Exception e) {
      log.error("MCP tool '{}' threw: {}", toolName, e.getMessage(), e);
      errorMessage = e.getMessage();
    } finally {
      if (progressToken != null) {
        tools.onToolCallProgress(null);
      }
    }
    return toCallToolResult(content, errorMessage);
  }

  /**
   * Builds the SDK result from the provider's content blocks.
   *
   * @param content the blocks returned by the tool, or {@code null}
   * @param errorMessage the message of the exception the tool threw, or {@code null} if it did not
   * @return the {@code tools/call} result
   */
  static McpSchema.CallToolResult toCallToolResult(
      final ArrayNode content, final String errorMessage) {
    // A tool that returned a failure (e.g. a relayed external MCP tool's error) marks its block
    // via ToolErrors rather than throwing.
    final boolean flagged = ToolErrors.takeError(content);
    final ObjectNode result = MAPPER.createObjectNode();
    if (errorMessage == null && content == null) {
      result.putArray("content");
    } else if (content == null) {
      result.set("content", textContent("Tool execution failed: " + errorMessage));
    } else {
      result.set("content", content);
    }
    result.put("isError", errorMessage != null || flagged);
    McpSchema.CallToolResult converted;
    try {
      converted = MAPPER.convertValue(result, McpSchema.CallToolResult.class);
    } catch (IllegalArgumentException e) {
      log.error("MCP tool returned content that is not valid MCP content: {}", e.getMessage());
      final ObjectNode failure = MAPPER.createObjectNode().put("isError", true);
      failure.set("content", textContent("Tool returned invalid content: " + e.getMessage()));
      converted = MAPPER.convertValue(failure, McpSchema.CallToolResult.class);
    }
    return converted;
  }

  private static Consumer<String> progressSink(
      final McpSyncServerExchange exchange, final Object progressToken) {
    // The spec requires progress to increase with every notification.
    final AtomicInteger progress = new AtomicInteger();
    return message -> {
      try {
        exchange.progressNotification(
            McpSchema.ProgressNotification.builder(progressToken, progress.incrementAndGet())
                .message(message)
                .build());
      } catch (RuntimeException e) {
        // A disconnected client must not abort the tool.
        log.debug("Dropped MCP progress notification: {}", e.getMessage());
      }
    };
  }

  // ── Prompts ───────────────────────────────────────────────────────────────

  /** One SDK prompt specification per entry of {@link McpToolProvider#getPromptInfo()}. */
  List<SyncPromptSpecification> promptSpecifications() {
    final List<SyncPromptSpecification> specs = new ArrayList<>();
    for (final JsonNode node : tools.getPromptInfo().path("prompts")) {
      final McpSchema.Prompt prompt = MAPPER.convertValue(node, McpSchema.Prompt.class);
      specs.add(new SyncPromptSpecification(prompt, this::getPrompt));
    }
    return specs;
  }

  /**
   * Handles one {@code prompts/get} by delegating to {@link McpToolProvider#getPrompt}.
   *
   * @param exchange the SDK exchange (unused)
   * @param request the {@code prompts/get} request
   * @return the prompt result
   * @throws McpError with code {@code -32602} when the provider rejects the prompt name/arguments
   */
  McpSchema.GetPromptResult getPrompt(
      final McpSyncServerExchange exchange, final McpSchema.GetPromptRequest request) {
    try {
      final ObjectNode result = tools.getPrompt(request.name(), toNode(request.arguments()));
      return MAPPER.convertValue(result, McpSchema.GetPromptResult.class);
    } catch (IllegalArgumentException e) {
      final McpError error =
          McpError.builder(McpSchema.ErrorCodes.INVALID_PARAMS).message(e.getMessage()).build();
      error.initCause(e);
      throw error;
    }
  }

  // ── Helpers ───────────────────────────────────────────────────────────────

  private static JsonNode toNode(final Map<String, Object> arguments) {
    return arguments == null ? MAPPER.createObjectNode() : MAPPER.valueToTree(arguments);
  }

  private static ArrayNode textContent(final String text) {
    final ArrayNode blocks = MAPPER.createArrayNode();
    blocks.addObject().put("type", "text").put("text", text);
    return blocks;
  }
}
