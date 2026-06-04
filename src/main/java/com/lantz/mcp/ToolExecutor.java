package com.lantz.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

/**
 * Executes a {@link ToolDefinition} and returns MCP content blocks.
 *
 * Equivalent to {@code BiFunction<JsonNode, String, ArrayNode>} but declares
 * {@code throws Exception} so implementations can propagate checked exceptions
 * without wrapping.
 *
 * Typical usage as a lambda in {@link ToolDefinition#of}:
 * <pre>
 * (args, memoryKey) -> {
 *     String input = args.path("param").asText();
 *     // ... business logic ...
 *     JsonNodeFactory f = JsonNodeFactory.instance;
 *     return f.arrayNode().add(
 *         f.objectNode().put("type", "text").put("text", "Result: " + input));
 * }
 * </pre>
 */
@FunctionalInterface
public interface ToolExecutor {

    /**
     * @param arguments  JSON object of tool arguments from the MCP {@code tools/call} request
     * @param memoryKey  session key for sub-agent chat-memory continuity
     * @return           MCP content-block array
     */
    ArrayNode execute(JsonNode arguments, String memoryKey) throws Exception;
}
