package com.lantz.mcp.tools;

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

    /**
     * Creates a fully configured tool definition.
     *
     * @param name        the MCP tool identifier, e.g. {@code "generate_image"}; must not be null
     * @param description human-readable description of when and why the LLM should call this tool;
     *                    appears in {@code tools/list} and governs tool selection; must not be null
     * @param parameters  ordered list of {@link ToolParameter} instances that define the
     *                    {@code inputSchema}; pass an empty list if the tool takes no arguments
     * @param matcher     predicate that returns {@code true} when a natural-language prompt
     *                    warrants calling this tool (used by {@link McpToolProvider#findMcpTool})
     * @param executor    lambda or method reference that performs the actual tool work and
     *                    returns an MCP content-block array; must not be null
     */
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

    /**
     * Returns the MCP tool name — returned by {@code tools/list}, expected in {@code tools/call}.
     *
     * @return the tool name; never {@code null}
     */
    public String name() { return name; }

    /**
     * Returns the LLM-readable description of when and why to call this tool.
     *
     * @return the tool description; never {@code null}
     */
    public String description() { return description; }

    /**
     * Returns the ordered list of input parameters used to build the MCP {@code inputSchema}.
     *
     * @return an unmodifiable list; may be empty if the tool takes no arguments
     */
    public List<ToolParameter> parameters() { return parameters; }

    // ── Runtime ───────────────────────────────────────────────────────────────

    /**
     * Returns {@code true} if the prompt warrants invoking this tool.
     *
     * <p>Keep predicates conservative — false positives call the tool on unrelated prompts.</p>
     *
     * @param prompt the natural-language prompt to test
     * @return {@code true} if the tool's predicate matches the prompt
     */
    public boolean hasTool(String prompt) { return matcher.test(prompt); }

    /**
     * Executes the tool with the supplied arguments and returns MCP content blocks.
     *
     * @param arguments  JSON object of tool arguments from the MCP {@code tools/call} request
     * @param memoryKey  session key for sub-agent chat-memory continuity
     * @return           MCP content-block array (e.g. {@code [{"type":"text","text":"..."}]})
     * @throws Exception if the executor fails; the transport converts this to {@code isError: true}
     */
    public ArrayNode executeTool(JsonNode arguments, String memoryKey) throws Exception {
        return executor.execute(arguments, memoryKey);
    }

    // ── Factory ───────────────────────────────────────────────────────────────

    /**
     * Convenience factory equivalent to calling the constructor — reads more
     * naturally in a {@code List.of()} initialiser.
     *
     * @param name        the MCP tool identifier; must not be null
     * @param description description shown to the LLM in {@code tools/list}; must not be null
     * @param parameters  list of {@link ToolParameter} instances for the {@code inputSchema}
     * @param matcher     predicate deciding whether a prompt should invoke this tool
     * @param executor    implementation that performs the tool's work
     * @return            a new {@code ToolDefinition} with the given components
     */
    public static ToolDefinition of(String name,
                                     String description,
                                     List<ToolParameter> parameters,
                                     Predicate<String> matcher,
                                     ToolExecutor executor) {
        return new ToolDefinition(name, description, parameters, matcher, executor);
    }
}
