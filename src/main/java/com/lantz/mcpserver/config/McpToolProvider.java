package com.lantz.mcpserver.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.pojo.ToolDefinition;
import com.lantz.mcpserver.pojo.ToolParameter;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Abstraction over an MCP tool set.
 *
 * <p>Single abstract method: {@link #toolDefinitions()} — the ordered list of
 * {@link ToolDefinition} instances that describe and implement each tool.
 * Everything else is derived from that list via default methods:</p>
 * <ul>
 *   <li>{@link #findMcpTool} — first tool whose {@code hasTool()} matches the prompt</li>
 *   <li>{@link #dispatchToolCall} — finds the tool by name, calls {@code executeTool()}</li>
 *   <li>{@link #getToolInfo} — builds the MCP {@code tools/list} catalog; cached per class</li>
 *   <li>{@link #buildInitializeResult} — constructs the MCP {@code initialize} response;
 *       used by both {@code McpController} and {@code StdioMcpServer}</li>
 *   <li>{@link #getPromptInfo} — builds the MCP {@code prompts/list} response</li>
 *   <li>{@link #getPrompt} — builds the MCP {@code prompts/get} response</li>
 *   <li>{@link #buildPromptMessage} — produces the slash-command message text</li>
 * </ul>
 *
 * <p>Implementations may also override {@link #mcpServerName} and
 * {@link #mcpServerVersion} to advertise a custom server identity in the
 * {@code initialize} handshake.</p>
 */
public interface McpToolProvider {

    // ── Protocol constant ─────────────────────────────────────────────────────

    /** MCP protocol version implemented by this library. */
    String PROTOCOL_VERSION = "2024-11-05";

    // ── Single abstract method ────────────────────────────────────────────────

    /**
     * The ordered list of tools this provider exposes.
     * {@link #findMcpTool} matches in list order — put more specific tools first.
     *
     * @return an ordered list of {@link ToolDefinition} instances; must not be null
     */
    List<ToolDefinition> toolDefinitions();

    // ── Default: server identity ──────────────────────────────────────────────

    /**
     * Name reported in the MCP {@code initialize} response {@code serverInfo.name}.
     * Override to advertise a meaningful application name to MCP clients.
     *
     * @return the server name string; defaults to {@code "mcp-server"}
     */
    default String mcpServerName() { return "mcp-server"; }

    /**
     * Version reported in the MCP {@code initialize} response {@code serverInfo.version}.
     * Override to reflect the application's own version string.
     *
     * @return the server version string; defaults to {@code "1.0.0"}
     */
    default String mcpServerVersion() { return "1.0.0"; }

    // ── Default: progress hook ────────────────────────────────────────────────

    /**
     * Called by the SSE transport on the background tool-execution thread immediately
     * before and after a {@code tools/call} dispatch.
     *
     * <p>Override this in your {@link McpToolProvider} implementation to bind or clear
     * a progress sink on the calling thread.  The canonical pattern is:</p>
     * <pre>{@code
     * @Override
     * public void onToolCallProgress(Consumer<String> sink) {
     *     if (sink != null) ProgressContext.set(sink);
     *     else              ProgressContext.clear();
     * }
     * }</pre>
     *
     * <p>The default implementation is a no-op — tools run without any progress
     * reporting unless the hosting application overrides this method.</p>
     *
     * <p><strong>Threading:</strong> always called on the same thread that will execute
     * the tool, so thread-locals set here are visible throughout the tool call.</p>
     *
     * @param sink a progress consumer that emits MCP {@code notifications/progress}
     *             SSE events back to the client, or {@code null} to clear the sink
     *             after the tool call completes
     */
    default void onToolCallProgress(java.util.function.Consumer<String> sink) {}

    // ── Default: initialize response ──────────────────────────────────────────

    /**
     * Builds the {@code result} object for an MCP {@code initialize} request.
     *
     * Both {@code McpController} (HTTP) and {@code StdioMcpServer} (stdio) call
     * this method so the response structure is defined exactly once.  The caller
     * is responsible for wrapping the result in the JSON-RPC envelope and — for
     * the HTTP transport — attaching the {@code Mcp-Session-Id} response header.
     *
     * @param requestBody the full JSON-RPC request body (used to extract client info for logging)
     * @return the {@code result} {@link ObjectNode} ready to embed in the JSON-RPC response
     */
    default ObjectNode buildInitializeResult(JsonNode requestBody) {
        JsonNodeFactory f = JsonNodeFactory.instance;
        ObjectNode result = f.objectNode();
        result.put("protocolVersion", PROTOCOL_VERSION);
        ObjectNode caps = result.putObject("capabilities");
        caps.putObject("tools");
        caps.putObject("prompts");   // enables /mcp__server__name slash commands in Claude Code
        result.putObject("serverInfo")
              .put("name",    mcpServerName())
              .put("version", mcpServerVersion());
        return result;
    }

    // ── Default: prompt routing ───────────────────────────────────────────────

    /**
     * Returns the name of the first tool whose {@link ToolDefinition#hasTool}
     * matches the prompt, or {@code null} if no tool matches.
     *
     * @param prompt the (already-stripped) user prompt to test against each tool's predicate
     * @return the matching tool's {@link ToolDefinition#name()}, or {@code null}
     */
    default String findMcpTool(String prompt) {
        return toolDefinitions().stream()
                .filter(t -> t.hasTool(prompt))
                .map(ToolDefinition::name)
                .findFirst()
                .orElse(null);
    }

    // ── Default: tool execution ───────────────────────────────────────────────

    /**
     * Finds the tool whose name matches {@code toolName} (case-insensitive) and
     * calls its {@link ToolDefinition#executeTool}.
     *
     * @param toolName  the MCP tool name from the {@code tools/call} request
     * @param arguments JSON object of tool arguments from the {@code tools/call} request
     * @param memoryKey session key passed through to the tool for sub-agent continuity
     * @return          MCP content-block array returned by the matching tool
     * @throws IllegalArgumentException if no tool with the given name is registered
     * @throws Exception                if the tool's executor throws
     */
    default ArrayNode dispatchToolCall(String toolName, JsonNode arguments, String memoryKey)
            throws Exception {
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
     * Builds the MCP {@code tools/list} result object from the {@link ToolDefinition}
     * list. Cached after the first call — invalidate by clearing {@link #TOOL_CATALOG_CACHE}.
     *
     * @return an {@link ObjectNode} of the form {@code {"tools":[{"name":...,"description":...,"inputSchema":{...}}]}}
     */
    default ObjectNode getToolInfo() {
        return TOOL_CATALOG_CACHE.computeIfAbsent(this.getClass(),
                cls -> buildCatalog(toolDefinitions()));
    }

    // ── Default: MCP prompts ──────────────────────────────────────────────────

    /**
     * Builds the MCP {@code prompts/list} result, auto-derived from
     * {@link #toolDefinitions()}.  Each tool becomes one prompt with the same
     * name, description, and arguments.
     *
     * <p>Claude Code registers each prompt as the slash command
     * {@code /mcp__{serverKey}__{promptName}}, so users can invoke tools
     * directly without waiting for the AI to detect them.</p>
     *
     * @return an {@link ObjectNode} of the form
     *         {@code {"prompts":[{"name":...,"description":...,"arguments":[...]}]}}
     */
    default ObjectNode getPromptInfo() {
        JsonNodeFactory f = JsonNodeFactory.instance;
        ArrayNode prompts = f.arrayNode();
        for (ToolDefinition def : toolDefinitions()) {
            ObjectNode prompt = f.objectNode()
                    .put("name",        def.name())
                    .put("description", def.description());
            ArrayNode args = prompt.putArray("arguments");
            for (ToolParameter param : def.parameters()) {
                ObjectNode arg = f.objectNode()
                        .put("name",        param.name())
                        .put("description", param.description())
                        .put("required",    true);
                args.add(arg);
            }
            prompts.add(prompt);
        }
        return f.objectNode().set("prompts", prompts);
    }

    /**
     * Builds the MCP {@code prompts/get} result for the named prompt.
     *
     * <p>Returns a single user-role message whose text is produced by
     * {@link #buildPromptMessage}.  When Claude Code injects this message into the
     * conversation and sends it to {@code /v1/messages}, the router's keyword
     * detection fires the corresponding tool.</p>
     *
     * @param name the prompt name (matches a tool name)
     * @param args the argument values supplied by the user
     * @return the prompt result object ready to embed in the JSON-RPC response
     * @throws IllegalArgumentException if no prompt with the given name exists
     */
    default ObjectNode getPrompt(String name, JsonNode args) {
        ToolDefinition tool = toolDefinitions().stream()
                .filter(t -> t.name().equalsIgnoreCase(name))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown prompt: " + name));

        JsonNodeFactory f = JsonNodeFactory.instance;
        ObjectNode result   = f.objectNode().put("description", tool.description());
        ObjectNode message  = result.putArray("messages").addObject();
        message.put("role", "user");
        message.putObject("content")
               .put("type", "text")
               .put("text", buildPromptMessage(tool, args));
        return result;
    }

    /**
     * Produces the text injected into the conversation when a prompt slash command
     * is invoked.  The default format {@code "Use {toolName}: {firstParamValue}"}
     * works for any tool: the tool name itself always contains the keywords needed
     * to trigger the router's detection predicates (e.g. {@code get_weather_forecast}
     * contains "weather").
     *
     * <p>Override in your {@link McpToolProvider} implementation to produce more
     * natural messages for specific tools:</p>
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
    default String buildPromptMessage(ToolDefinition tool, JsonNode args) {
        List<ToolParameter> params = tool.parameters();
        if (params.isEmpty()) return "Use tool: " + tool.name();
        String firstValue = args.path(params.get(0).name()).asText("").strip();
        return "Use " + tool.name() + ": " + firstValue;
    }

    private static ObjectNode buildCatalog(List<ToolDefinition> defs) {
        JsonNodeFactory f = JsonNodeFactory.instance;
        ArrayNode tools = f.arrayNode();

        for (ToolDefinition def : defs) {
            ObjectNode properties = f.objectNode();
            ArrayNode  required   = f.arrayNode();

            for (ToolParameter param : def.parameters()) {
                ObjectNode schema = f.objectNode().put("type", "string");
                if (param.description() != null && !param.description().isBlank())
                    schema.put("description", param.description());
                properties.set(param.name(), schema);
                required.add(param.name());
            }

            ObjectNode inputSchema = f.objectNode().put("type", "object");
            inputSchema.set("properties", properties);
            inputSchema.set("required",   required);

            ObjectNode tool = f.objectNode()
                    .put("name",        def.name())
                    .put("description", def.description());
            tool.set("inputSchema", inputSchema);
            tools.add(tool);
        }

        ObjectNode result = f.objectNode();
        result.set("tools", tools);
        return result;
    }
}
