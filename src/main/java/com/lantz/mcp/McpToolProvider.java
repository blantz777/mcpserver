package com.lantz.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Abstraction over an MCP tool set.
 *
 * Single abstract method: {@link #toolDefinitions()} — the ordered list of
 * {@link ToolDefinition} instances that describe and implement each tool.
 * Everything else is derived from that list via default methods:
 *
 *   {@link #findMcpTool}           — first tool whose hasTool() matches the prompt
 *   {@link #dispatchToolCall}      — finds the tool by name, calls executeTool()
 *   {@link #getToolInfo}           — builds the MCP tools/list catalog; cached per class
 *   {@link #buildInitializeResult} — constructs the MCP initialize response object;
 *                                    used by both McpController and StdioMcpServer
 *
 * Implementations may also override {@link #mcpServerName} and
 * {@link #mcpServerVersion} to advertise a custom server identity in the
 * {@code initialize} handshake.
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
        result.putObject("capabilities").putObject("tools");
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
