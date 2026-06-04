package com.lantz.mcp;

/**
 * Describes a single input parameter of a {@link ToolDefinition}.
 *
 * Maps directly to one entry in the MCP {@code inputSchema.properties} object:
 * <pre>
 * "properties": {
 *   "prompt": { "type": "string", "description": "Detailed image description." }
 * }
 * </pre>
 */
public record ToolParameter(String name, String description) {}
