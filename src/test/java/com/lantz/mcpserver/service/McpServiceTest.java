package com.lantz.mcpserver.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpToolProvider;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletResponse;

@ExtendWith(MockitoExtension.class)
class McpServiceTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;
  private static final ObjectMapper OM = new ObjectMapper();

  @Mock private McpToolProvider toolProvider;

  private McpService service;

  @BeforeEach
  void setUp() {
    lenient().when(toolProvider.mcpServerName()).thenCallRealMethod();
    lenient().when(toolProvider.mcpServerVersion()).thenCallRealMethod();
    lenient().when(toolProvider.buildInitializeResult(any())).thenCallRealMethod();
    service = new McpService(toolProvider);
  }

  @AfterEach
  void clearCache() {
    McpToolProvider.TOOL_CATALOG_CACHE.clear();
  }

  private ResponseEntity<ObjectNode> handle(String json) throws Exception {
    return service.handleJsonRpc(OM.readTree(json), null);
  }

  private ResponseEntity<ObjectNode> handle(String json, String sessionId) throws Exception {
    return service.handleJsonRpc(OM.readTree(json), sessionId);
  }

  // ── Notifications (no id) → 202 ───────────────────────────────────────────

  @Test
  void notification_missingId_returns202NoContent() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");
    assertAll(
        () -> assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED),
        () -> assertThat(r.getBody()).isNull());
  }

  @Test
  void notification_nullId_returns202NoContent() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/foo\",\"id\":null}");
    assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
  }

  // ── initialize ────────────────────────────────────────────────────────────

  @Test
  void initialize_returns200WithProtocolVersion() throws Exception {
    var r =
        handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"initialize",
                 "params":{"protocolVersion":"2024-11-05","clientInfo":{"name":"test-client"}}}
                """);
    ObjectNode body = r.getBody();
    if (Objects.isNull(body)) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK),
        () -> assertThat(body).isNotNull(),
        () -> assertThat(body.path("jsonrpc").asText()).isEqualTo("2.0"),
        () -> assertThat(body.path("id").asInt()).isEqualTo(1),
        () ->
            assertThat(body.path("result").path("protocolVersion").asText())
                .isEqualTo("2024-11-05"),
        () ->
            assertThat(body.path("result").path("serverInfo").path("name").asText())
                .isEqualTo("mcp-server"),
        () ->
            assertThat(body.path("result").path("capabilities").path("tools").isMissingNode())
                .isFalse());
  }

  @Test
  void initialize_assignsNewSessionIdOnEachCall() throws Exception {
    String req = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}";
    var r1 = handle(req);
    var r2 = handle(req);
    String sid1 = r1.getHeaders().getFirst("Mcp-Session-Id");
    String sid2 = r2.getHeaders().getFirst("Mcp-Session-Id");
    assertAll(
        () -> assertThat(sid1).isNotNull(),
        () -> assertThat(sid2).isNotNull(),
        () -> assertThat(sid1).isNotEqualTo(sid2));
  }

  @Test
  void initialize_withoutParams_usesDefaults() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"initialize\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertThat(r.getBody().path("result").path("protocolVersion").asText()).isEqualTo("2024-11-05");
  }

  // ── ping ──────────────────────────────────────────────────────────────────

  @Test
  void ping_returnsEmptyResult() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":42,\"method\":\"ping\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK),
        () -> assertThat(r.getBody().path("id").asInt()).isEqualTo(42),
        () -> assertThat(r.getBody().path("result").isEmpty()).isTrue());
  }

  // ── tools/list ────────────────────────────────────────────────────────────

  @Test
  void toolsList_delegatesToProvider() throws Exception {
    ObjectNode toolInfo = F.objectNode();
    toolInfo
        .putArray("tools")
        .add(F.objectNode().put("name", "generate_image").put("description", "Makes images"));
    when(toolProvider.getToolInfo()).thenReturn(toolInfo);

    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () ->
            assertThat(r.getBody().path("result").path("tools").get(0).path("name").asText())
                .isEqualTo("generate_image"),
        () -> verify(toolProvider).getToolInfo());
  }

  @Test
  void toolsList_returnsJsonrpcEnvelope() throws Exception {
    ObjectNode toolInfo = F.objectNode();
    toolInfo.putArray("tools").addObject().put("name", "t").put("description", "d");
    when(toolProvider.getToolInfo()).thenReturn(toolInfo);

    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":\"list-1\",\"method\":\"tools/list\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("jsonrpc").asText()).isEqualTo("2.0"),
        () -> assertThat(r.getBody().path("id").asText()).isEqualTo("list-1"),
        () -> assertThat(r.getBody().has("result")).isTrue());
  }

  // ── tools/call — success ──────────────────────────────────────────────────

  @Test
  void toolsCall_success_returnsContentAndIsErrorFalse() throws Exception {
    ArrayNode content =
        F.arrayNode().add(F.objectNode().put("type", "text").put("text", "image generated"));
    when(toolProvider.dispatchToolCall(eq("generate_image"), any(JsonNode.class), anyString()))
        .thenReturn(content);

    var r =
        handle(
            """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"generate_image","arguments":{"prompt":"sunset"}}}
                """,
            "session-abc");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("result").path("isError").asBoolean()).isFalse(),
        () ->
            assertThat(r.getBody().path("result").path("content").get(0).path("text").asText())
                .isEqualTo("image generated"));
  }

  @Test
  void toolsCall_withSessionId_usesItAsMemoryKeyPrefix() throws Exception {
    String[] capturedKey = {null};
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenAnswer(
            inv -> {
              capturedKey[0] = inv.getArgument(2);
              return F.arrayNode();
            });

    handle(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"t\",\"arguments\":{}}}",
        "my-session");
    assertThat(capturedKey[0]).isEqualTo("mcp:my-session");
  }

  @Test
  void toolsCall_withNullSessionId_generatesMemoryKey() throws Exception {
    String[] capturedKey = {null};
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenAnswer(
            inv -> {
              capturedKey[0] = inv.getArgument(2);
              return F.arrayNode();
            });

    handle(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"t\",\"arguments\":{}}}");
    assertAll(
        () -> assertThat(capturedKey[0]).startsWith("mcp:"),
        () -> assertThat(capturedKey[0]).hasSizeGreaterThan("mcp:".length()));
  }

  @Test
  void toolsCall_withBlankSessionId_generatesMemoryKey() throws Exception {
    String[] capturedKey = {null};
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenAnswer(
            inv -> {
              capturedKey[0] = inv.getArgument(2);
              return F.arrayNode();
            });

    handle(
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
            + "\"params\":{\"name\":\"t\",\"arguments\":{}}}",
        "   ");
    assertAll(
        () -> assertThat(capturedKey[0]).startsWith("mcp:"),
        () -> assertThat(capturedKey[0]).hasSizeGreaterThan("mcp:".length()));
  }

  // ── tools/call — failure ──────────────────────────────────────────────────

  @Test
  void toolsCall_toolThrows_returnsIsErrorTrueWithMessage() throws Exception {
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenThrow(new RuntimeException("generation failed"));

    var r =
        handle(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"bad_tool\",\"arguments\":{}}}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("result").path("isError").asBoolean()).isTrue(),
        () ->
            assertThat(r.getBody().path("result").path("content").get(0).path("text").asText())
                .contains("generation failed"));
  }

  @Test
  void toolsCall_toolThrowsCheckedException_returnsIsErrorTrue() throws Exception {
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenThrow(new Exception("checked error"));

    var r =
        handle(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"t\",\"arguments\":{}}}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("result").path("isError").asBoolean()).isTrue(),
        () ->
            assertThat(r.getBody().path("result").path("content").get(0).path("type").asText())
                .isEqualTo("text"));
  }

  // ── tools/call SSE — handleToolsCallSse ───────────────────────────────────

  private static MockHttpServletResponse mockResp() {
    MockHttpServletResponse r = new MockHttpServletResponse();
    r.setCharacterEncoding("UTF-8");
    return r;
  }

  private static String sseBody(MockHttpServletResponse r) {
    return new String(r.getContentAsByteArray(), StandardCharsets.UTF_8);
  }

  @Test
  void handleToolsCallSse_dispatchesToolAndWritesResult() throws Exception {
    ArrayNode content = F.arrayNode().add(F.objectNode().put("type", "text").put("text", "done"));
    when(toolProvider.dispatchToolCall(eq("my_tool"), any(), anyString())).thenReturn(content);

    MockHttpServletResponse resp = mockResp();
    service.handleToolsCallSse(
        OM.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"my_tool\",\"arguments\":{}}}"),
        "sse-session",
        resp);

    assertAll(
        () -> verify(toolProvider).dispatchToolCall(eq("my_tool"), any(), eq("mcp:sse-session")),
        () -> assertThat(sseBody(resp)).contains("\"result\"").contains("\"isError\":false"));
  }

  @Test
  void handleToolsCallSse_callsOnToolCallProgressHookAndSendsNotifications() throws Exception {
    java.util.function.Consumer<String>[] capturedSink = new java.util.function.Consumer[1];
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenAnswer(
            inv -> {
              if (capturedSink[0] != null) capturedSink[0].accept("⏳ test progress");
              return F.arrayNode();
            });
    doAnswer(
            inv -> {
              capturedSink[0] = inv.getArgument(0);
              return null;
            })
        .when(toolProvider)
        .onToolCallProgress(any());

    MockHttpServletResponse resp = mockResp();
    service.handleToolsCallSse(
        OM.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"t\",\"arguments\":{}}}"),
        "s",
        resp);

    assertAll(
        () ->
            assertThat(sseBody(resp)).contains("notifications/progress").contains("test progress"),
        () -> verify(toolProvider, atLeastOnce()).onToolCallProgress(isNull()));
  }

  @Test
  void handleToolsCallSse_usesClientSuppliedProgressToken() throws Exception {
    // A present, non-null _meta.progressToken exercises the non-missing / non-null / asText()
    // branch of progress-token resolution (default tests omit it, taking the random-UUID path).
    java.util.function.Consumer<String>[] capturedSink = new java.util.function.Consumer[1];
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenAnswer(
            inv -> {
              if (capturedSink[0] != null) capturedSink[0].accept("working");
              return F.arrayNode();
            });
    doAnswer(
            inv -> {
              capturedSink[0] = inv.getArgument(0);
              return null;
            })
        .when(toolProvider)
        .onToolCallProgress(any());

    MockHttpServletResponse resp = mockResp();
    service.handleToolsCallSse(
        OM.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"t\",\"arguments\":{},"
                + "\"_meta\":{\"progressToken\":\"tok-xyz\"}}}"),
        "s",
        resp);

    assertThat(sseBody(resp)).contains("\"progressToken\":\"tok-xyz\"");
  }

  @Test
  void handleToolsCallSse_withNullSession_generatesMemoryKey() throws Exception {
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString())).thenReturn(F.arrayNode());

    MockHttpServletResponse resp = mockResp();
    service.handleToolsCallSse(
        OM.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"t\",\"arguments\":{}}}"),
        null,
        resp);

    verify(toolProvider)
        .dispatchToolCall(
            anyString(), any(), argThat(k -> k.startsWith("mcp:") && k.length() > "mcp:".length()));
  }

  @Test
  void handleToolsCallSse_toolThrows_writesIsErrorTrue() throws Exception {
    when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
        .thenThrow(new RuntimeException("oops"));

    MockHttpServletResponse resp = mockResp();
    service.handleToolsCallSse(
        OM.readTree(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"bad\",\"arguments\":{}}}"),
        "s",
        resp);

    // executeToolCall catches tool exceptions and returns isError:true
    assertThat(sseBody(resp)).contains("\"isError\":true").contains("oops");
  }

  // ── Unknown method → error ────────────────────────────────────────────────

  @Test
  void unknownMethod_returnsJsonRpcError32601() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"unknown/method\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("error").path("code").asInt()).isEqualTo(-32601),
        () ->
            assertThat(r.getBody().path("error").path("message").asText())
                .contains("unknown/method"));
  }

  @Test
  void unknownMethod_errorResponseHasCorrectId() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":\"err-id\",\"method\":\"bad\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("id").asText()).isEqualTo("err-id"),
        () -> assertThat(r.getBody().path("jsonrpc").asText()).isEqualTo("2.0"),
        () -> assertThat(r.getBody().has("error")).isTrue(),
        () -> assertThat(r.getBody().has("result")).isFalse());
  }

  // ── ID types ──────────────────────────────────────────────────────────────

  @Test
  void numericId_isPreservedInResponse() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"ping\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertThat(r.getBody().path("id").asInt()).isEqualTo(99);
  }

  @Test
  void stringId_isPreservedInResponse() throws Exception {
    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":\"req-abc\",\"method\":\"ping\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertThat(r.getBody().path("id").asText()).isEqualTo("req-abc");
  }

  // ── prompts/list ──────────────────────────────────────────────────────────

  @Test
  void promptsList_delegatesToProvider() throws Exception {
    ObjectNode promptInfo = F.objectNode();
    promptInfo
        .putArray("prompts")
        .addObject()
        .put("name", "generate_image")
        .put("description", "Generates an image.");
    when(toolProvider.getPromptInfo()).thenReturn(promptInfo);

    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"prompts/list\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () ->
            assertThat(r.getBody().path("result").path("prompts").get(0).path("name").asText())
                .isEqualTo("generate_image"),
        () -> verify(toolProvider).getPromptInfo());
  }

  @Test
  void promptsList_returnsJsonrpcEnvelope() throws Exception {
    ObjectNode pi = F.objectNode();
    pi.putArray("prompts").addObject().put("name", "t");
    when(toolProvider.getPromptInfo()).thenReturn(pi);

    var r = handle("{\"jsonrpc\":\"2.0\",\"id\":\"x\",\"method\":\"prompts/list\"}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("jsonrpc").asText()).isEqualTo("2.0"),
        () -> assertThat(r.getBody().path("id").asText()).isEqualTo("x"),
        () -> assertThat(r.getBody().has("result")).isTrue());
  }

  // ── prompts/get ───────────────────────────────────────────────────────────

  @Test
  void promptsGet_success_returnsMessages() throws Exception {
    ObjectNode promptResult = F.objectNode().put("description", "Generates an image.");
    promptResult
        .putArray("messages")
        .addObject()
        .put("role", "user")
        .putObject("content")
        .put("type", "text")
        .put("text", "generate_image: a sunset");
    when(toolProvider.getPrompt(eq("generate_image"), any())).thenReturn(promptResult);

    var r =
        handle(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"prompts/get\","
                + "\"params\":{\"name\":\"generate_image\",\"arguments\":{\"prompt\":\"a sunset\"}}}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () ->
            assertThat(r.getBody().path("result").path("description").asText())
                .isEqualTo("Generates an image."),
        () ->
            assertThat(r.getBody().path("result").path("messages").get(0).path("role").asText())
                .isEqualTo("user"));
  }

  @Test
  void promptsGet_unknownPrompt_returnsError32602() throws Exception {
    when(toolProvider.getPrompt(eq("no_such"), any()))
        .thenThrow(new IllegalArgumentException("Unknown prompt: no_such"));

    var r =
        handle(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"prompts/get\","
                + "\"params\":{\"name\":\"no_such\",\"arguments\":{}}}");
    if (Objects.isNull(r.getBody())) {
      fail("No body found");
    }
    assertAll(
        () -> assertThat(r.getBody().path("error").path("code").asInt()).isEqualTo(-32602),
        () -> assertThat(r.getBody().path("error").path("message").asText()).contains("no_such"));
  }

  // ── Constructor ───────────────────────────────────────────────────────────

  @Test
  void constructor_acceptsToolProvider() {
    assertThat(new McpService(toolProvider)).isNotNull();
  }
}
