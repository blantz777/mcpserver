package com.lantz.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.lantz.mcp.tools.ToolDefinition;
import com.lantz.mcp.tools.ToolExecutor;
import com.lantz.mcp.tools.ToolParameter;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class ToolDefinitionTest {

    // ── Parameter record ──────────────────────────────────────────────────────

    @Test
    void parameter_storesNameAndDescription() {
        var p = new ToolParameter("prompt", "Image description");
        assertThat(p.name()).isEqualTo("prompt");
        assertThat(p.description()).isEqualTo("Image description");
    }

    @Test
    void parameter_equality_basedOnFields() {
        var a = new ToolParameter("x", "desc");
        var b = new ToolParameter("x", "desc");
        var c = new ToolParameter("x", "other");
        assertThat(a).isEqualTo(b);
        assertThat(a).isNotEqualTo(c);
    }

    @Test
    void parameter_toString_containsFields() {
        var p = new ToolParameter("myParam", "my desc");
        assertThat(p.toString()).contains("myParam", "my desc");
    }

    // ── ToolDefinition.of() factory ───────────────────────────────────────────

    @Test
    void of_returnsInstanceWithCorrectName() {
        var td = ToolDefinition.of("my_tool", "desc", List.of(),
                p -> false, (a, k) -> null);
        assertThat(td.name()).isEqualTo("my_tool");
    }

    @Test
    void of_returnsInstanceWithCorrectDescription() {
        var td = ToolDefinition.of("t", "Tool description here", List.of(),
                p -> false, (a, k) -> null);
        assertThat(td.description()).isEqualTo("Tool description here");
    }

    @Test
    void of_returnsInstanceWithCorrectParameters() {
        var params = List.of(
                new ToolParameter("a", "first"),
                new ToolParameter("b", "second"));
        var td = ToolDefinition.of("t", "d", params, p -> false, (a, k) -> null);
        assertThat(td.parameters()).hasSize(2);
        assertThat(td.parameters().get(0).name()).isEqualTo("a");
        assertThat(td.parameters().get(1).name()).isEqualTo("b");
    }

    @Test
    void of_returnsInstanceWithEmptyParameters() {
        var td = ToolDefinition.of("t", "d", List.of(), p -> false, (a, k) -> null);
        assertThat(td.parameters()).isEmpty();
    }

    // ── hasTool() ─────────────────────────────────────────────────────────────

    @Test
    void hasTool_returnsTrueWhenPredicateMatches() {
        var td = ToolDefinition.of("t", "d", List.of(),
                p -> p.contains("image"), (a, k) -> null);
        assertThat(td.hasTool("create an image")).isTrue();
    }

    @Test
    void hasTool_returnsFalseWhenPredicateDoesNotMatch() {
        var td = ToolDefinition.of("t", "d", List.of(),
                p -> p.contains("image"), (a, k) -> null);
        assertThat(td.hasTool("what is the weather")).isFalse();
    }

    @Test
    void hasTool_passesPromptVerbatimToPredicate() {
        String[] captured = {null};
        var td = ToolDefinition.of("t", "d", List.of(),
                p -> { captured[0] = p; return true; }, (a, k) -> null);
        td.hasTool("exact prompt text");
        assertThat(captured[0]).isEqualTo("exact prompt text");
    }

    // ── executeTool() ─────────────────────────────────────────────────────────

    @Test
    void executeTool_invokesExecutorWithCorrectArguments() throws Exception {
        var f = JsonNodeFactory.instance;
        var args = f.objectNode().put("prompt", "test");
        var expectedResult = f.arrayNode().add(f.objectNode().put("type", "text").put("text", "ok"));

        JsonNode[] capturedArgs = {null};
        String[] capturedKey = {null};

        var td = ToolDefinition.of("t", "d", List.of(),
                p -> false,
                (a, k) -> {
                    capturedArgs[0] = a;
                    capturedKey[0] = k;
                    return expectedResult;
                });

        var result = td.executeTool(args, "session-123");
        assertThat(result).isSameAs(expectedResult);
        assertThat(capturedKey[0]).isEqualTo("session-123");
    }

    @Test
    void executeTool_propagatesCheckedExceptions() {
        var td = ToolDefinition.of("t", "d", List.of(),
                p -> false,
                (a, k) -> { throw new RuntimeException("generation failed"); });

        assertThatThrownBy(() -> td.executeTool(JsonNodeFactory.instance.objectNode(), "key"))
                .isInstanceOf(RuntimeException.class)
                .hasMessage("generation failed");
    }

    @Test
    void executeTool_propagatesCheckedException() {
        var td = ToolDefinition.of("t", "d", List.of(),
                p -> false,
                (a, k) -> { throw new Exception("checked"); });

        assertThatThrownBy(() -> td.executeTool(JsonNodeFactory.instance.objectNode(), "key"))
                .isInstanceOf(Exception.class)
                .hasMessage("checked");
    }

    // ── Executor functional interface ─────────────────────────────────────────

    @Test
    void executor_canBeUsedAsLambda() throws Exception {
        var f = JsonNodeFactory.instance;
        ToolExecutor exec = (args, key) ->
                f.arrayNode().add(f.objectNode().put("type", "text").put("text", key));

        var result = exec.execute(f.objectNode(), "test-key");
        assertThat(result.get(0).path("text").asText()).isEqualTo("test-key");
    }
}
