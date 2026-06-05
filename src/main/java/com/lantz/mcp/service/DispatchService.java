package com.lantz.mcp.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.tools.McpToolProvider;

/**
 * Base class for routing a prompt to the appropriate agent and returning the response.
 *
 * <p>This is the boundary between generic protocol services (Anthropic, OpenAI, Ollama)
 * and the cluster-specific routing implementation.</p>
 *
 * <p>{@link #findMcpTool} defaults to {@code null} — deployments that have no MCP
 * tool catalog do not need to override it.  All callers are required to handle the
 * {@code null} return gracefully.</p>
 */
public abstract class DispatchService {

    /**
     * Routes a prompt to the appropriate agent based on the model hint and
     * returns the text response.
     */
    public abstract String dispatch(String prompt, String modelHint, String sessionId);

    /**
     * Returns the name of the first MCP tool whose predicate matches the prompt,
     * or {@code null} if none match or if this deployment has no tool catalog.
     * Callers must handle {@code null}.
     */
    public String findMcpTool(String prompt) {
        return null;
    }

    /**
     * Returns the underlying {@link McpToolProvider}, or {@code null} if this
     * deployment has no MCP tool catalog.
     */
    public abstract McpToolProvider getMcpTools();

    /**
     * Builds the tool input JSON for the given tool name by extracting the relevant
     * content from the natural-language prompt.  Used by both the Anthropic and
     * Ollama service paths.
     */
    public ObjectNode buildToolArguments(ObjectMapper mapper, McpToolProvider provider,
                                         String toolName, String prompt) {
        return mapper.createObjectNode();
    }
}
