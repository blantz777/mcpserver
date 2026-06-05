package com.lantz.mcp.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.lantz.mcp.tools.ToolDefinition;

import java.util.Collections;
import java.util.List;

/**
 * Supplies deployment-specific configuration to the generic router infrastructure.
 *
 * <p>Implement this interface and register the implementation as a Spring bean to
 * configure the model catalogue, external MCP tool list, and any other
 * deployment-specific behaviour.</p>
 */
public abstract class LocalConfig {

    /**
     * Returns the models to advertise in the {@code GET /v1/models} response.
     *
     * <p>Each element is a two-element {@code String[]} of {@code {id, description}}.
     * The {@code id} becomes the OpenAI model identifier; {@code description} is
     * included as a non-standard field for human readability.</p>
     *
     * <p>Defaults to an empty array — deployments with no curated model list
     * do not need to override this.</p>
     */
    public String[][] getModelsList() {
        return new String[0][];
    }

    /**
     * Returns all tool definitions from external MCP servers connected by this
     * deployment.
     *
     * <p>These are merged with the internal cluster tools in {@code McpTools} to
     * form the complete tool catalogue served to MCP clients.</p>
     *
     * <p>Defaults to an empty list — deployments with no external MCP servers
     * do not need to override this.</p>
     */
    public List<ToolDefinition> allToolDefinitions() {
        return Collections.emptyList();
    }

    /**
     * Builds the prompt message injected into the conversation when a slash command
     * invokes an external tool.
     *
     * <p>Returns a tool-specific natural-language string that triggers the router's
     * keyword-detection predicate and reads well as a narration question.
     * Returns {@code null} for tools with no custom template; the caller falls back
     * to the generic {@code McpToolProvider.buildPromptMessage} default.</p>
     *
     * @param tool the external tool definition
     * @param args the argument values supplied by the user
     * @return a prompt message string, or {@code null} to use the generic default
     */
    public abstract String buildPromptMessage(ToolDefinition tool, JsonNode args);

    /**
     * System prompt injected into every direct Ollama streaming call.
     * Keep in sync with the {@code @SystemMessage} on {@code FastAgent}.
     * Defaults to an empty string.
     */
    public String getSystemMessage() {
        return "";
    }

    /**
     * The MCP server name for this deployment — used in tool namespace labels
     * ({@code mcp__serverName__toolName}) and in the MCP {@code initialize} handshake.
     * Must match the key in {@code ~/.claude.json} mcpServers.
     * Defaults to {@code "mcpserver"}.
     */
    public String getServerName() {
        return "mcpserver";
    }

    /** Base URL of the default (fast) Ollama node, e.g. {@code "http://10.0.1.251:11434"}. */
    public abstract String getDefaultModelUrl();

    /** Model name of the default (fast) Ollama model, e.g. {@code "qwen2.5:7b"}. Defaults to {@code "unknown"}. */
    public String getDefaultModelName() {
        return "unknown";
    }

    /** Request timeout for the default model, e.g. {@code "180s"}. */
    public abstract String getDefaultModelTimeout();

    /**
     * Returns {@link #getDefaultModelTimeout()} converted to milliseconds,
     * for use as an SSE emitter timeout.  Falls back to 180 000 ms on parse failure.
     */
    public long getDefaultModelTimeoutMs() {
        String t = getDefaultModelTimeout();
        if (t != null && t.endsWith("s")) {
            try { return Long.parseLong(t.substring(0, t.length() - 1)) * 1000L; }
            catch (NumberFormatException ignored) {}
        }
        return 180_000L;
    }
}
