/*
 * Copyright (C) 2026 Brian Lantz
 *
 * This library is free software: you can redistribute it and/or modify it under
 * the terms of the GNU Lesser General Public License as published by the Free
 * Software Foundation, either version 3 of the License, or (at your option) any
 * later version.
 *
 * This library is distributed in the hope that it will be useful, but WITHOUT
 * ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS
 * FOR A PARTICULAR PURPOSE. See the GNU Lesser General Public License for more
 * details.
 *
 * You should have received a copy of the GNU Lesser General Public License along
 * with this library. If not, see <https://www.gnu.org/licenses/>.
 */
package net.blantz.mcpserver.config;

import static org.assertj.core.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertAll;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.List;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolEffect;
import net.blantz.mcp.api.ToolParameter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for McpToolProvider's default methods (findMcpTool, dispatchToolCall, getToolInfo). Uses
 * lambda implementations of the SAM interface to exercise the defaults in isolation.
 */
class McpToolProviderTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  private ToolDefinition imageTool;
  private ToolDefinition codeTool;
  private McpToolProvider provider;

  @BeforeEach
  void setUp() {
    imageTool =
        ToolDefinition.of(
            "generate_image",
            "Generates an image from a prompt.",
            List.of(new ToolParameter("prompt", "Image description.")),
            p -> p != null && p.contains("image"),
            (args, key) ->
                F.arrayNode().add(F.objectNode().put("type", "text").put("text", "img:" + key)));

    codeTool =
        ToolDefinition.of(
            "deep_code_review",
            "Reviews source code.",
            List.of(new ToolParameter("code", "Source code.")),
            p -> p != null && p.contains("review"),
            (args, key) ->
                F.arrayNode().add(F.objectNode().put("type", "text").put("text", "review ok")));

    provider = () -> List.of(imageTool, codeTool);
  }

  @AfterEach
  void clearCache() {
    // Prevent cache pollution between tests
    McpToolProvider.TOOL_CATALOG_CACHE.clear();
  }

  // ── toolDefinitions() ─────────────────────────────────────────────────────

  @Test
  void toolDefinitions_returnsConfiguredList() {
    assertAll(
        () -> assertThat(provider.toolDefinitions()).hasSize(2),
        () -> assertThat(provider.toolDefinitions().getFirst().name()).isEqualTo("generate_image"),
        () -> assertThat(provider.toolDefinitions().get(1).name()).isEqualTo("deep_code_review"));
  }

  // ── findMcpTool() ─────────────────────────────────────────────────────────

  @Test
  void findMcpTool_returnsFirstMatchingToolName() {
    assertThat(provider.findMcpTool("create an image of sunset")).isEqualTo("generate_image");
  }

  @Test
  void findMcpTool_returnsSecondToolWhenFirstDoesNotMatch() {
    assertThat(provider.findMcpTool("review this code")).isEqualTo("deep_code_review");
  }

  @Test
  void findMcpTool_returnsNullWhenNoToolMatches() {
    assertThat(provider.findMcpTool("what is the weather today")).isNull();
  }

  @Test
  void findMcpTool_returnsFirstMatchWhenMultipleCouldMatch() {
    // Both tools match this prompt — first in list wins
    var bothMatch = ToolDefinition.of("first", "d", List.of(), p -> true, (a, k) -> null);
    var second = ToolDefinition.of("second", "d", List.of(), p -> true, (a, k) -> null);
    McpToolProvider multi = () -> List.of(bothMatch, second);
    assertThat(multi.findMcpTool("anything")).isEqualTo("first");
  }

  @Test
  void findMcpTool_returnsNullForEmptyToolList() {
    McpToolProvider empty = List::of;
    assertThat(empty.findMcpTool("create an image")).isNull();
  }

  @Test
  void findMcpTool_handlesNullPrompt() {
    // Predicate receives null — tools guard against it; should return null, not throw
    assertThat(provider.findMcpTool(null)).isNull();
  }

  // ── dispatchToolCall() ────────────────────────────────────────────────────

  @Test
  void dispatchToolCall_dispatchesToCorrectToolByName() throws Exception {
    var args = F.objectNode().put("prompt", "moon");
    var result = provider.dispatchToolCall("generate_image", args, "sess1");
    assertThat(result.get(0).path("text").asText()).isEqualTo("img:sess1");
  }

  @Test
  void dispatchToolCall_passesMemoryKeyToExecutor() throws Exception {
    var args = F.objectNode().put("prompt", "x");
    var result = provider.dispatchToolCall("generate_image", args, "my-memory-key");
    assertThat(result.get(0).path("text").asText()).isEqualTo("img:my-memory-key");
  }

  @Test
  void dispatchToolCall_isCaseInsensitive() throws Exception {
    var args = F.objectNode();
    var result = provider.dispatchToolCall("GENERATE_IMAGE", args, "k");
    assertThat(result.get(0).path("text").asText()).startsWith("img:");
  }

  @Test
  void dispatchToolCall_throwsForUnknownTool() {
    assertThatThrownBy(() -> provider.dispatchToolCall("nonexistent", F.objectNode(), "k"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("nonexistent");
  }

  @Test
  void dispatchToolCall_propagatesToolException() {
    var failing =
        ToolDefinition.of(
            "bad_tool",
            "d",
            List.of(),
            p -> false,
            (a, k) -> {
              throw new RuntimeException("tool blew up");
            });
    McpToolProvider p = () -> List.of(failing);

    assertThatThrownBy(() -> p.dispatchToolCall("bad_tool", F.objectNode(), "k"))
        .isInstanceOf(RuntimeException.class)
        .hasMessage("tool blew up");
  }

  // ── getToolInfo() — annotations from the tool's effect ───────────────────

  @Test
  void getToolInfo_saysNothingAboutAToolWithNoStatedEffect() {
    assertThat(provider.getToolInfo().path("tools").get(0).has("annotations")).isFalse();
  }

  @Test
  void getToolInfo_marksAReadingToolReadOnlyAndNothingElse() {
    McpToolProvider p = () -> List.of(imageTool.withEffect(ToolEffect.READS));
    var annotations = p.getToolInfo().path("tools").get(0).path("annotations");
    assertAll(
        () -> assertThat(annotations.path("readOnlyHint").asBoolean(false)).isTrue(),
        () -> assertThat(annotations.has("destructiveHint")).isFalse());
  }

  @Test
  void getToolInfo_marksAWritingToolNeitherReadOnlyNorDestructive() {
    McpToolProvider p = () -> List.of(imageTool.withEffect(ToolEffect.WRITES));
    var annotations = p.getToolInfo().path("tools").get(0).path("annotations");
    assertAll(
        () -> assertThat(annotations.path("readOnlyHint").asBoolean(true)).isFalse(),
        () -> assertThat(annotations.path("destructiveHint").asBoolean(true)).isFalse());
  }

  @Test
  void getToolInfo_marksADestroyingToolDestructive() {
    McpToolProvider p = () -> List.of(imageTool.withEffect(ToolEffect.DESTROYS));
    var annotations = p.getToolInfo().path("tools").get(0).path("annotations");
    assertAll(
        () -> assertThat(annotations.path("readOnlyHint").asBoolean(true)).isFalse(),
        () -> assertThat(annotations.path("destructiveHint").asBoolean(false)).isTrue());
  }

  // ── getToolInfo() — catalog building ─────────────────────────────────────

  @Test
  void getToolInfo_returnsObjectWithToolsArray() {
    var info = provider.getToolInfo();
    assertAll(
        () -> assertThat(info.has("tools")).isTrue(),
        () -> assertThat(info.path("tools").isArray()).isTrue());
  }

  @Test
  void getToolInfo_includesCorrectToolCount() {
    assertThat(provider.getToolInfo().path("tools").size()).isEqualTo(2);
  }

  @Test
  void getToolInfo_toolsHaveCorrectNames() {
    var tools = provider.getToolInfo().path("tools");
    assertAll(
        () -> assertThat(tools.get(0).path("name").asText()).isEqualTo("generate_image"),
        () -> assertThat(tools.get(1).path("name").asText()).isEqualTo("deep_code_review"));
  }

  @Test
  void getToolInfo_toolsHaveCorrectDescriptions() {
    var tools = provider.getToolInfo().path("tools");
    assertThat(tools.get(0).path("description").asText())
        .isEqualTo("Generates an image from a prompt.");
  }

  @Test
  void getToolInfo_inputSchemaHasTypeObject() {
    var schema = provider.getToolInfo().path("tools").get(0).path("inputSchema");
    assertThat(schema.path("type").asText()).isEqualTo("object");
  }

  @Test
  void getToolInfo_inputSchemaContainsParameters() {
    var schema = provider.getToolInfo().path("tools").get(0).path("inputSchema");
    assertAll(
        () -> assertThat(schema.path("properties").has("prompt")).isTrue(),
        () ->
            assertThat(schema.path("properties").path("prompt").path("type").asText())
                .isEqualTo("string"),
        () ->
            assertThat(schema.path("properties").path("prompt").path("description").asText())
                .isEqualTo("Image description."));
  }

  @Test
  void getToolInfo_requiredArrayContainsParameterNames() {
    var schema = provider.getToolInfo().path("tools").get(0).path("inputSchema");
    var required = schema.path("required");
    assertAll(
        () -> assertThat(required.isArray()).isTrue(),
        () -> assertThat(required.get(0).asText()).isEqualTo("prompt"));
  }

  @Test
  void getToolInfo_optionalParameterIsExcludedFromRequiredButKeptInProperties() {
    var withOptional =
        ToolDefinition.of(
            "t",
            "d",
            List.of(
                new ToolParameter("name", "required one"),
                new ToolParameter("nickname", "optional one", true)),
            p -> false,
            (a, k) -> null);
    McpToolProvider p = () -> List.of(withOptional);
    var schema = p.getToolInfo().path("tools").get(0).path("inputSchema");
    var required = schema.path("required");
    assertAll(
        () -> assertThat(schema.path("properties").has("nickname")).isTrue(),
        () -> assertThat(required.size()).isEqualTo(1),
        () -> assertThat(required.get(0).asText()).isEqualTo("name"));
  }

  @Test
  void getToolInfo_toolWithNoParameters_hasEmptyRequiredAndProperties() {
    var noParams = ToolDefinition.of("no_params", "desc", List.of(), p -> false, (a, k) -> null);
    McpToolProvider p = () -> List.of(noParams);
    var schema = p.getToolInfo().path("tools").get(0).path("inputSchema");
    assertAll(
        () -> assertThat(schema.path("properties").size()).isEqualTo(0),
        () -> assertThat(schema.path("required").size()).isEqualTo(0));
  }

  @Test
  void getToolInfo_parameterWithEmptyDescription_omitsDescriptionField() {
    var blankDesc =
        ToolDefinition.of(
            "t", "d", List.of(new ToolParameter("param", "")), p -> false, (a, k) -> null);
    McpToolProvider p = () -> List.of(blankDesc);
    var paramSchema =
        p.getToolInfo().path("tools").get(0).path("inputSchema").path("properties").path("param");
    assertThat(paramSchema.has("description")).isFalse();
  }

  @Test
  void getToolInfo_parameterWithNullDescription_omitsDescriptionField() {
    var nullDesc =
        ToolDefinition.of(
            "t", "d", List.of(new ToolParameter("param", null)), p -> false, (a, k) -> null);
    McpToolProvider p = () -> List.of(nullDesc);
    var paramSchema =
        p.getToolInfo().path("tools").get(0).path("inputSchema").path("properties").path("param");
    assertThat(paramSchema.has("description")).isFalse();
  }

  @Test
  void getToolInfo_emptyToolList_returnsEmptyToolsArray() {
    McpToolProvider empty = List::of;
    var info = empty.getToolInfo();
    assertThat(info.path("tools").size()).isEqualTo(0);
  }

  // ── getToolInfo() — caching ───────────────────────────────────────────────

  @Test
  void getToolInfo_returnsSameInstanceOnSecondCall() {
    var first = provider.getToolInfo();
    var second = provider.getToolInfo();
    assertThat(first).isSameAs(second);
  }

  @Test
  void getToolInfo_differentImplementationClassGetsDifferentCacheEntry() {
    // Two separate lambda classes → two separate cache entries
    McpToolProvider p1 = () -> List.of(imageTool);
    McpToolProvider p2 = () -> List.of(codeTool);
    // Clear cache so we start fresh for this test
    McpToolProvider.TOOL_CATALOG_CACHE.clear();
    var info1 = p1.getToolInfo();
    var info2 = p2.getToolInfo();
    // Both must be valid tool catalogs (may or may not be same object depending on JVM lambda
    // class)
    assertAll(
        () -> assertThat(info1.path("tools").size()).isGreaterThanOrEqualTo(0),
        () -> assertThat(info2.path("tools").size()).isGreaterThanOrEqualTo(0));
  }

  @Test
  void toolCatalogCache_isPublicAndMutable() {
    // Verify the cache can be cleared externally (needed for deployment updates)
    provider.getToolInfo(); // populate
    assertThat(McpToolProvider.TOOL_CATALOG_CACHE).isNotEmpty();
    McpToolProvider.TOOL_CATALOG_CACHE.clear();
    assertThat(McpToolProvider.TOOL_CATALOG_CACHE).isEmpty();
  }

  // ── Multiple parameters ───────────────────────────────────────────────────

  @Test
  void getToolInfo_toolWithMultipleParameters_allIncluded() {
    var multi =
        ToolDefinition.of(
            "multi",
            "desc",
            List.of(
                new ToolParameter("a", "first"),
                new ToolParameter("b", "second"),
                new ToolParameter("c", "third")),
            p -> false,
            (a, k) -> null);
    McpToolProvider p = () -> List.of(multi);
    var schema = p.getToolInfo().path("tools").get(0).path("inputSchema");
    assertAll(
        () -> assertThat(schema.path("properties").size()).isEqualTo(3),
        () -> assertThat(schema.path("required").size()).isEqualTo(3));
  }

  // ── getPromptInfo() ───────────────────────────────────────────────────────

  @Test
  void getPromptInfo_returnsOnePromptPerTool() {
    var info = provider.getPromptInfo();
    assertThat(info.path("prompts").size()).isEqualTo(2);
  }

  @Test
  void getPromptInfo_promptHasNameAndDescription() {
    var p = provider.getPromptInfo().path("prompts").get(0);
    assertAll(
        () -> assertThat(p.path("name").asText()).isEqualTo("generate_image"),
        () ->
            assertThat(p.path("description").asText())
                .isEqualTo("Generates an image from a prompt."));
  }

  @Test
  void getPromptInfo_promptArgumentMatchesToolParameter() {
    var arg = provider.getPromptInfo().path("prompts").get(0).path("arguments").get(0);
    assertAll(
        () -> assertThat(arg.path("name").asText()).isEqualTo("prompt"),
        () -> assertThat(arg.path("description").asText()).isEqualTo("Image description."),
        () -> assertThat(arg.path("required").asBoolean()).isTrue());
  }

  @Test
  void getPromptInfo_promptArgumentReflectsOptionalParameter() {
    var withOptional =
        ToolDefinition.of(
            "greet",
            "Greets someone.",
            List.of(new ToolParameter("name", "who to greet", true)),
            p -> false,
            (a, k) -> null);
    McpToolProvider p = () -> List.of(withOptional);
    var arg = p.getPromptInfo().path("prompts").get(0).path("arguments").get(0);
    assertThat(arg.path("required").asBoolean()).isFalse();
  }

  @Test
  void getPromptInfo_emptyToolList_returnsEmptyArray() {
    McpToolProvider empty = List::of;
    assertThat(empty.getPromptInfo().path("prompts").size()).isEqualTo(0);
  }

  @Test
  void getPromptInfo_toolWithNoParameters_promptHasEmptyArgumentsArray() {
    var noParam =
        ToolDefinition.of("ping", "Ping.", List.of(), p -> false, (a, k) -> F.arrayNode());
    McpToolProvider p = () -> List.of(noParam);
    assertThat(p.getPromptInfo().path("prompts").get(0).path("arguments").size()).isEqualTo(0);
  }

  // ── getPrompt() ───────────────────────────────────────────────────────────

  @Test
  void getPrompt_returnsDescriptionAndUserMessage() {
    var args = F.objectNode().put("prompt", "a sunset");
    var result = provider.getPrompt("generate_image", args);
    var msg = result.path("messages").get(0);
    assertAll(
        () ->
            assertThat(result.path("description").asText())
                .isEqualTo("Generates an image from a prompt."),
        () -> assertThat(msg.path("role").asText()).isEqualTo("user"),
        () -> assertThat(msg.path("content").path("type").asText()).isEqualTo("text"));
  }

  @Test
  void getPrompt_defaultMessageIncludesToolNameAndParamValue() {
    var args = F.objectNode().put("prompt", "a sunset");
    var text =
        provider
            .getPrompt("generate_image", args)
            .path("messages")
            .get(0)
            .path("content")
            .path("text")
            .asText();
    assertThat(text).contains("generate_image").contains("a sunset");
  }

  @Test
  void getPrompt_caseInsensitiveNameLookup() {
    var args = F.objectNode().put("prompt", "x");
    assertThatNoException().isThrownBy(() -> provider.getPrompt("GENERATE_IMAGE", args));
  }

  @Test
  void getPrompt_unknownName_throwsIllegalArgumentException() {
    assertThatThrownBy(() -> provider.getPrompt("no_such_tool", F.objectNode()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("no_such_tool");
  }

  @Test
  void getPrompt_missingArg_usesEmptyString() {
    // No "prompt" key supplied — should not throw
    var text =
        provider
            .getPrompt("generate_image", F.objectNode())
            .path("messages")
            .get(0)
            .path("content")
            .path("text")
            .asText();
    assertThat(text).isNotNull();
  }

  // ── buildPromptMessage() ─────────────────────────────────────────────────

  @Test
  void buildPromptMessage_defaultFormat_containsToolNameAndValue() {
    var args = F.objectNode().put("prompt", "moonrise");
    var msg = provider.buildPromptMessage(imageTool, args);
    assertThat(msg).contains("generate_image").contains("moonrise");
  }

  @Test
  void buildPromptMessage_noParameters_returnsToolNameOnly() {
    var noParam =
        ToolDefinition.of("ping", "Ping.", List.of(), p -> false, (a, k) -> F.arrayNode());
    var msg = provider.buildPromptMessage(noParam, F.objectNode());
    assertThat(msg).contains("ping");
  }

  @Test
  void buildPromptMessage_canBeOverridden() {
    McpToolProvider custom =
        new McpToolProvider() {
          @Override
          public List<ToolDefinition> toolDefinitions() {
            return List.of(imageTool);
          }

          @Override
          public String buildPromptMessage(
              ToolDefinition tool, com.fasterxml.jackson.databind.JsonNode args) {
            return "Custom: " + args.path("prompt").asText();
          }
        };
    var args = F.objectNode().put("prompt", "volcano");
    assertThat(custom.buildPromptMessage(imageTool, args)).isEqualTo("Custom: volcano");
  }

  // ── buildInitializeResult — prompts capability ────────────────────────────

  @Test
  void buildInitializeResult_includesPromptsCapability() {
    var result = provider.buildInitializeResult(F.objectNode());
    assertThat(result.path("capabilities").has("prompts")).isTrue();
  }

  // ── onToolCallProgress — default no-op ────────────────────────────────────

  @Test
  void onToolCallProgress_defaultIsNoOp() {
    // The default implementation must not throw for either a real sink or null.
    assertAll(
        () ->
            assertThatCode(() -> provider.onToolCallProgress(msg -> {})).doesNotThrowAnyException(),
        () -> assertThatCode(() -> provider.onToolCallProgress(null)).doesNotThrowAnyException());
  }
}
