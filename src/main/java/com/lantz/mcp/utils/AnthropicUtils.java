package com.lantz.mcp.utils;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.springframework.stereotype.Component;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helpers for parsing Claude Code's Anthropic message format.
 *
 * <p>Claude Code injects proprietary XML-like tags into user messages (system
 * reminders, slash-command metadata, session wrappers). These helpers strip or
 * extract from those tags so the actual user content reaches routing logic
 * cleanly.</p>
 *
 * <p>Injected into {@link com.lantz.airouter.service.AnthropicService} via
 * constructor; all calls are instance calls rather than static.</p>
 */
@Component
public class AnthropicUtils {

    // ── Prompt sanitisation ───────────────────────────────────────────────────

    /**
     * Strips all Claude Code meta-injection blocks from a prompt, leaving only
     * the actual user text.
     *
     * <p>Tag handling:</p>
     * <ul>
     *   <li>{@code <system-reminder>} — removed entirely (CLAUDE.md, skills, date)</li>
     *   <li>{@code <command-name>} — removed entirely (tool identifier)</li>
     *   <li>{@code <command-message>} — removed entirely (tool description)</li>
     *   <li>{@code <command-args>} — tags stripped, <strong>content kept</strong>
     *       (this IS the user's slash-command argument)</li>
     *   <li>{@code <local-command-stdout>} / {@code <local-command-stderr>} — removed entirely</li>
     *   <li>{@code <session>} — tags stripped, content kept (same as command-args)</li>
     * </ul>
     */
    public String stripSystemReminders(String prompt) {
        if (prompt == null) return "";

        String cleaned = prompt
                .replaceAll("(?s)<system-reminder>.*?</system-reminder>", "")
                .replaceAll("(?s)<command-name>.*?</command-name>", "")
                .replaceAll("(?s)<command-message>.*?</command-message>", "")
                .replaceAll("(?s)<local-command-stdout>.*?</local-command-stdout>", "")
                .replaceAll("(?s)<local-command-stderr>.*?</local-command-stderr>", "");

        // <command-args> and <session> wrap real user text — strip tags, keep content
        Matcher cmdArgs = Pattern.compile("(?s)<command-args>(.*?)</command-args>").matcher(cleaned);
        if (cmdArgs.find()) cleaned = cmdArgs.replaceAll("$1");

        Matcher session = Pattern.compile("(?s)<session>(.*?)</session>").matcher(cleaned);
        if (session.find()) cleaned = session.group(1);

        return cleaned.replaceAll("[ \\t]+", " ").strip();
    }

    // ── Tool-result detection ─────────────────────────────────────────────────

    /**
     * If the last user message in {@code body} is a {@code tool_result} block,
     * extracts and returns its text content; returns {@code null} for a normal
     * user prompt.
     */
    public String extractToolResultText(JsonNode body) {
        JsonNode messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) return null;
        JsonNode lastMsg = messages.get(messages.size() - 1);
        if (!"user".equals(lastMsg.path("role").asText())) return null;
        JsonNode content = lastMsg.path("content");
        if (!content.isArray()) return null;
        for (JsonNode block : content) {
            if ("tool_result".equals(block.path("type").asText())) {
                JsonNode tc = block.path("content");
                if (tc.isTextual()) return tc.asText();
                if (tc.isArray()) {
                    StringBuilder sb = new StringBuilder();
                    for (JsonNode item : tc)
                        if ("text".equals(item.path("type").asText()))
                            sb.append(item.path("text").asText());
                    return sb.toString();
                }
            }
        }
        return null;
    }

    // ── Slash-command parsing ─────────────────────────────────────────────────

    /**
     * Extracts the bare MCP tool name from a slash-command invocation.
     *
     * <p>Checks {@code <command-name>} and {@code <command-message>} tags (Claude
     * Code places the qualified name in either, with or without a leading "/"),
     * and also {@code <local-command-stdout>Unknown command: …} which appears
     * when Claude Code fails to parse a multi-word inline argument.</p>
     *
     * <p>Example: {@code <command-name>mcp__private-cluster__generate_image</command-name>}
     * → {@code "generate_image"}</p>
     *
     * @param rawPrompt unstripped prompt text
     * @return bare tool name, or {@code null} if not an MCP slash-command message
     */
    public String extractSlashCommandTool(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;

        Matcher m = Pattern.compile(
                "(?i)<command-(?:name|message)>\\s*/?mcp__[^_<]+__([^<\\s]+)")
                .matcher(rawPrompt);
        if (m.find()) return m.group(1).strip();

        Matcher failed = Pattern.compile(
                "(?i)<local-command-stdout>\\s*Unknown command:\\s*/?mcp__[^_<\\s]+__([^<\\s]+)")
                .matcher(rawPrompt);
        return failed.find() ? failed.group(1).strip() : null;
    }

    /**
     * Extracts the content of the {@code <command-args>} tag.
     *
     * <p>For MCP prompt slash commands the raw user argument lives in
     * {@code <command-args>}.  Using this directly avoids confusion with the
     * {@code buildPromptMessage} text that may appear as plain text in the same
     * prompt.</p>
     *
     * @param rawPrompt unstripped prompt text
     * @return the argument content, or {@code null} if absent or blank
     */
    public String extractSlashCommandArgs(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;
        Matcher m = Pattern.compile("(?s)<command-args>(.*?)</command-args>")
                           .matcher(rawPrompt);
        if (!m.find()) return null;
        String content = m.group(1).strip();
        return content.isEmpty() ? null : content;
    }

    /**
     * Extracts the argument portion of an inline slash-command line.
     *
     * <p>When Claude Code fails to parse a multi-word argument, the raw message
     * contains the full command line as plain text.  This method finds that line
     * and returns everything after the tool name.</p>
     *
     * <p>Example: {@code "/mcp__private-cluster__get_weather_forecast the weather tomorrow in Tampa, FL"}
     * → {@code "the weather tomorrow in Tampa, FL"}</p>
     *
     * @param rawPrompt unstripped prompt text
     * @return the inline argument, or {@code null} if no slash-command line is found
     */
    public String extractInlineSlashCommandArgs(String rawPrompt) {
        if (rawPrompt == null || rawPrompt.isBlank()) return null;
        Matcher m = Pattern.compile("(?m)^/?mcp__[^_\\s]+__\\S+\\s+(.+)$")
                           .matcher(rawPrompt);
        if (!m.find()) return null;
        String args = m.group(1).strip();
        return args.isEmpty() ? null : args;
    }

    // ── Tool argument construction ────────────────────────────────────────────

    /** Extracts text from an MCP tool result content array. */
    public String extractTextFromToolResult(ArrayNode result) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : result)
            if ("text".equals(item.path("type").asText()))
                sb.append(item.path("text").asText(""));
        return sb.toString();
    }

}
