package com.lantz.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;

import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Self-contained definition of a single MCP tool.
 *
 * A value class carrying everything needed for the MCP tool catalog and for
 * runtime routing and execution:
 *
 *   name()        — MCP tool identifier, e.g. "generate_image"
 *   description() — LLM-readable description of when to call this tool
 *   parameters()  — ordered list of ToolParameter instances for the inputSchema
 *   hasTool()     — prompt-detection predicate
 *   executeTool() — tool implementation via ToolExecutor
 *
 * Use the static of() factory for concise construction:
 *
 *   ToolDefinition.of(
 *       "generate_image",
 *       "Use this when the user asks to generate any image or picture.",
 *       List.of(new ToolParameter("prompt", "Detailed visual description.")),
 *       prompt -> prompt.toLowerCase().contains("image"),
 *       (args, key) -> generateImageContent(args)
 *   )
 */
public final class ToolDefinition {

    private final String              name;
    private final String              description;
    private final List<ToolParameter> parameters;
    private final Predicate<String>   matcher;
    private final ToolExecutor        executor;

    public ToolDefinition(String name,
                          String description,
                          List<ToolParameter> parameters,
                          Predicate<String> matcher,
                          ToolExecutor executor) {
        this.name        = Objects.requireNonNull(name,        "name");
        this.description = Objects.requireNonNull(description, "description");
        this.parameters  = List.copyOf(parameters);
        this.matcher     = Objects.requireNonNull(matcher,     "matcher");
        this.executor    = Objects.requireNonNull(executor,    "executor");
    }

    // ── Accessors ─────────────────────────────────────────────────────────────

    /** MCP tool name — returned by tools/list, expected in tools/call. */
    public String name() { return name; }

    /** LLM-readable description of when and why to call this tool. */
    public String description() { return description; }

    /** Ordered list of input parameters; used to build inputSchema. */
    public List<ToolParameter> parameters() { return parameters; }

    // ── Runtime ───────────────────────────────────────────────────────────────

    /**
     * Returns true if the prompt warrants invoking this tool.
     * Keep predicates conservative — false positives call the tool on unrelated prompts.
     */
    public boolean hasTool(String prompt) { return matcher.test(prompt); }

    /**
     * Executes the tool and returns MCP content blocks.
     *
     * @param arguments  JSON object of tool arguments from the MCP tools/call request
     * @param memoryKey  session key for sub-agent chat-memory continuity
     */
    public ArrayNode executeTool(JsonNode arguments, String memoryKey) throws Exception {
        return executor.execute(arguments, memoryKey);
    }

    // ── Factory ───────────────────────────────────────────────────────────────

    /**
     * Convenience factory equivalent to calling the constructor — reads more
     * naturally in a List.of() initialiser.
     */
    public static ToolDefinition of(String name,
                                     String description,
                                     List<ToolParameter> parameters,
                                     Predicate<String> matcher,
                                     ToolExecutor executor) {
        return new ToolDefinition(name, description, parameters, matcher, executor);
    }
}
