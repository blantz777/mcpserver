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
package net.blantz.mcpserver.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolEffect;
import net.blantz.mcp.api.ToolParameter;
import org.jspecify.annotations.Nullable;

/**
 * Abstraction over an MCP tool set.
 *
 * <p>Single abstract method: {@link #toolDefinitions()} — the ordered list of {@link
 * ToolDefinition} instances that describe and implement each tool. Everything else is derived from
 * that list via default methods:
 *
 * <ul>
 *   <li>{@link #findMcpTool} — first tool whose {@code hasTool()} matches the prompt
 *   <li>{@link #dispatchToolCall} — finds the tool by name, calls {@code executeTool()}
 *   <li>{@link #getToolInfo} — builds the MCP {@code tools/list} catalog; cached per class
 *   <li>{@link #buildInitializeResult} — constructs the MCP {@code initialize} response; used by
 *       both {@code McpController} and {@code StdioMcpServer}
 *   <li>{@link #getPromptInfo} — builds the MCP {@code prompts/list} response
 *   <li>{@link #getPrompt} — builds the MCP {@code prompts/get} response
 *   <li>{@link #buildPromptMessage} — produces the slash-command message text
 * </ul>
 *
 * <p>Implementations may also override {@link #mcpServerName} and {@link #mcpServerVersion} to
 * advertise a custom server identity in the {@code initialize} handshake.
 */
public interface McpToolProvider {

  // ── Protocol constant ─────────────────────────────────────────────────────

  /**
   * Latest MCP protocol version supported by this library. Informational: the transports (MCP Java
   * SDK) negotiate the version with each client — HTTP supports 2025-03-26, 2025-06-18 and
   * 2025-11-25; stdio additionally 2024-11-05.
   */
  String PROTOCOL_VERSION = "2025-11-25";

  // ── Single abstract method ────────────────────────────────────────────────

  /**
   * The ordered list of tools this provider exposes. {@link #findMcpTool} matches in list order —
   * put more specific tools first.
   *
   * @return an ordered list of {@link ToolDefinition} instances; must not be null
   */
  List<ToolDefinition> toolDefinitions();

  // ── Default: server identity ──────────────────────────────────────────────

  /**
   * Name reported in the MCP {@code initialize} response {@code serverInfo.name}. Override to
   * advertise a meaningful application name to MCP clients.
   *
   * @return the server name string; defaults to {@code "mcp-server"}
   */
  default String mcpServerName() {
    return "mcp-server";
  }

  /**
   * Version reported in the MCP {@code initialize} response {@code serverInfo.version}. Override to
   * reflect the application's own version string.
   *
   * @return the server version string; defaults to {@code "1.0.0"}
   */
  default String mcpServerVersion() {
    return "1.0.0";
  }

  // ── Default: progress hook ────────────────────────────────────────────────

  /**
   * Called by the SSE transport on the background tool-execution thread immediately before and
   * after a {@code tools/call} dispatch.
   *
   * <p>Override this in your {@link McpToolProvider} implementation to bind or clear a progress
   * sink on the calling thread. The canonical pattern is:
   *
   * <pre>{@code
   * @Override
   * public void onToolCallProgress(Consumer<String> sink) {
   *     if (sink != null) ProgressContext.set(sink);
   *     else              ProgressContext.clear();
   * }
   * }</pre>
   *
   * <p>The default implementation is a no-op — tools run without any progress reporting unless the
   * hosting application overrides this method.
   *
   * <p><strong>Threading:</strong> always called on the same thread that will execute the tool, so
   * thread-locals set here are visible throughout the tool call.
   *
   * @param sink a progress consumer that emits MCP {@code notifications/progress} SSE events back
   *     to the client, or {@code null} to clear the sink after the tool call completes
   */
  default void onToolCallProgress(java.util.function.@Nullable Consumer<String> sink) {}

  // ── Default: initialize response ──────────────────────────────────────────

  /**
   * Describes the server for an MCP {@code initialize} response.
   *
   * <p>Both transports call this once, when the MCP server is built (with an empty request body),
   * and take {@code serverInfo.name}, {@code serverInfo.version} and the optional {@code
   * instructions} string from it. {@code protocolVersion} and {@code capabilities} are
   * informational only: the MCP Java SDK negotiates the protocol version per client, and the
   * library advertises exactly the features it implements ({@code tools} and {@code prompts}).
   *
   * @param requestBody the full JSON-RPC request body (used to extract client info for logging)
   * @return the {@code result} {@link ObjectNode} ready to embed in the JSON-RPC response
   */
  default ObjectNode buildInitializeResult(JsonNode requestBody) {
    final JsonNodeFactory nodeFactory = JsonNodeFactory.instance;
    final ObjectNode result = nodeFactory.objectNode();
    result.put("protocolVersion", PROTOCOL_VERSION);
    final ObjectNode caps = result.putObject("capabilities");
    caps.putObject("tools");
    caps.putObject("prompts"); // enables /mcp__server__name slash commands in Claude Code
    result.putObject("serverInfo").put("name", mcpServerName()).put("version", mcpServerVersion());
    return result;
  }

  // ── Default: prompt routing ───────────────────────────────────────────────

  /**
   * Returns the name of the first tool whose {@link ToolDefinition#hasTool} matches the prompt, or
   * {@code null} if no tool matches.
   *
   * @param prompt the (already-stripped) user prompt to test against each tool's predicate
   * @return the matching tool's {@link ToolDefinition#name()}, or {@code null}
   */
  default @Nullable String findMcpTool(final String prompt) {
    return toolDefinitions().stream()
        .filter(t -> t.hasTool(prompt))
        .map(ToolDefinition::name)
        .findFirst()
        .orElse(null);
  }

  // ── Default: tool execution ───────────────────────────────────────────────

  /**
   * Finds the tool whose name matches {@code toolName} (case-insensitive) and calls its {@link
   * ToolDefinition#executeTool}.
   *
   * @param toolName the MCP tool name from the {@code tools/call} request
   * @param arguments JSON object of tool arguments from the {@code tools/call} request
   * @param memoryKey session key passed through to the tool for sub-agent continuity
   * @return MCP content-block array returned by the matching tool
   * @throws IllegalArgumentException if no tool with the given name is registered
   * @throws Exception if the tool's executor throws
   */
  default ArrayNode dispatchToolCall(
      final String toolName, final JsonNode arguments, final String memoryKey) throws Exception {
    return toolDefinitions().stream()
        .filter(t -> t.name().equalsIgnoreCase(toolName))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Unknown tool: " + toolName))
        .executeTool(arguments, memoryKey);
  }

  // ── Default: MCP catalog ──────────────────────────────────────────────────

  /** Per-implementation-class cache: avoids rebuilding the catalog on every request. */
  Map<Class<?>, ObjectNode> TOOL_CATALOG_CACHE = new ConcurrentHashMap<>();

  /**
   * Builds the MCP {@code tools/list} result object from the {@link ToolDefinition} list. Cached
   * after the first call — invalidate by clearing {@link #TOOL_CATALOG_CACHE}.
   *
   * @return an {@link ObjectNode} of the form {@code
   *     {"tools":[{"name":...,"description":...,"inputSchema":{...}}]}}
   */
  default ObjectNode getToolInfo() {
    return TOOL_CATALOG_CACHE.computeIfAbsent(
        this.getClass(), cls -> buildCatalog(toolDefinitions()));
  }

  // ── Default: MCP prompts ──────────────────────────────────────────────────

  /**
   * Builds the MCP {@code prompts/list} result, auto-derived from {@link #toolDefinitions()}. Each
   * tool becomes one prompt with the same name, description, and arguments.
   *
   * <p>Claude Code registers each prompt as the slash command {@code
   * /mcp__{serverKey}__{promptName}}, so users can invoke tools directly without waiting for the AI
   * to detect them.
   *
   * @return an {@link ObjectNode} of the form {@code
   *     {"prompts":[{"name":...,"description":...,"arguments":[...]}]}}
   */
  default ObjectNode getPromptInfo() {
    final JsonNodeFactory nodeFactory = JsonNodeFactory.instance;
    final ArrayNode prompts = nodeFactory.arrayNode();
    for (final ToolDefinition def : toolDefinitions()) {
      final ObjectNode prompt =
          nodeFactory.objectNode().put("name", def.name()).put("description", def.description());
      final ArrayNode args = prompt.putArray("arguments");
      for (final ToolParameter param : def.parameters()) {
        final ObjectNode arg =
            nodeFactory
                .objectNode()
                .put("name", param.name())
                .put("description", param.description())
                .put("required", !param.optional());
        args.add(arg);
      }
      prompts.add(prompt);
    }
    return nodeFactory.objectNode().set("prompts", prompts);
  }

  /**
   * Builds the MCP {@code prompts/get} result for the named prompt.
   *
   * <p>Returns a single user-role message whose text is produced by {@link #buildPromptMessage}.
   * When Claude Code injects this message into the conversation and sends it to {@code
   * /v1/messages}, the router's keyword detection fires the corresponding tool.
   *
   * @param name the prompt name (matches a tool name)
   * @param args the argument values supplied by the user
   * @return the prompt result object ready to embed in the JSON-RPC response
   * @throws IllegalArgumentException if no prompt with the given name exists
   */
  default ObjectNode getPrompt(final String name, final JsonNode args) {
    final ToolDefinition tool =
        toolDefinitions().stream()
            .filter(t -> t.name().equalsIgnoreCase(name))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Unknown prompt: " + name));

    final JsonNodeFactory nodeFactory = JsonNodeFactory.instance;
    final ObjectNode result = nodeFactory.objectNode().put("description", tool.description());
    final ObjectNode message = result.putArray("messages").addObject();
    message.put("role", "user");
    message.putObject("content").put("type", "text").put("text", buildPromptMessage(tool, args));
    return result;
  }

  /**
   * Produces the text injected into the conversation when a prompt slash command is invoked. The
   * default format {@code "Use {toolName}: {firstParamValue}"} works for any tool: the tool name
   * itself always contains the keywords needed to trigger the router's detection predicates (e.g.
   * {@code get_weather_forecast} contains "weather").
   *
   * <p>Override in your {@link McpToolProvider} implementation to produce more natural messages for
   * specific tools:
   *
   * <pre>
   * {@code @Override}
   * public String buildPromptMessage(ToolDefinition tool, JsonNode args) {
   *     return switch (tool.name()) {
   *         case "generate_image" ->
   *             "Please generate an image: " + args.path("prompt").asText();
   *         default -> McpToolProvider.super.buildPromptMessage(tool, args);
   *     };
   * }
   * </pre>
   *
   * @param tool the tool definition for the invoked prompt
   * @param args the argument values supplied by the user at the slash command
   * @return a non-null message string to inject into the conversation
   */
  default String buildPromptMessage(final ToolDefinition tool, final JsonNode args) {
    final List<ToolParameter> params = tool.parameters();
    final String message;
    if (params.isEmpty()) {
      message = "Use tool: " + tool.name();
    } else {
      final String firstValue = args.path(params.getFirst().name()).asText("").strip();
      message = "Use " + tool.name() + ": " + firstValue;
    }
    return message;
  }

  /** MCP tool annotations: what a client may assume before it asks the person. */
  private static void annotate(final ObjectNode tool, final ToolEffect effect) {
    if (effect != ToolEffect.UNSTATED) {
      final ObjectNode annotations = tool.putObject("annotations");
      annotations.put("readOnlyHint", effect.readOnly());
      if (!effect.readOnly()) {
        annotations.put("destructiveHint", effect == ToolEffect.DESTROYS);
      }
    }
  }

  private static ObjectNode buildCatalog(final List<ToolDefinition> defs) {
    final JsonNodeFactory nodeFactory = JsonNodeFactory.instance;
    final ArrayNode tools = nodeFactory.arrayNode();

    for (final ToolDefinition def : defs) {
      final ObjectNode properties = nodeFactory.objectNode();
      final ArrayNode required = nodeFactory.arrayNode();

      for (final ToolParameter param : def.parameters()) {
        final ObjectNode schema = nodeFactory.objectNode().put("type", param.type().jsonName());
        if (param.description() != null && !param.description().isBlank()) {
          schema.put("description", param.description());
        }
        properties.set(param.name(), schema);
        if (!param.optional()) required.add(param.name());
      }

      final ObjectNode inputSchema = nodeFactory.objectNode().put("type", "object");
      inputSchema.set("properties", properties);
      inputSchema.set("required", required);

      final ObjectNode tool =
          nodeFactory.objectNode().put("name", def.name()).put("description", def.description());
      tool.set("inputSchema", inputSchema);
      annotate(tool, def.effect());
      tools.add(tool);
    }

    final ObjectNode result = nodeFactory.objectNode();
    result.set("tools", tools);
    return result;
  }
}
