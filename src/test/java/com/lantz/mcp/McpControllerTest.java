package com.lantz.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.controller.McpController;
import com.lantz.mcp.tools.McpToolProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(MockitoExtension.class)
class McpControllerTest {

    private static final JsonNodeFactory F  = JsonNodeFactory.instance;
    private static final ObjectMapper    OM = new ObjectMapper();

    @Mock private McpToolProvider toolProvider;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        // buildInitializeResult and its helpers are default interface methods.
        // Mockito returns null for those unless told to call the real implementation.
        lenient().when(toolProvider.mcpServerName()).thenCallRealMethod();
        lenient().when(toolProvider.mcpServerVersion()).thenCallRealMethod();
        lenient().when(toolProvider.buildInitializeResult(any())).thenCallRealMethod();
        mockMvc = MockMvcBuilders.standaloneSetup(new McpController(toolProvider)).build();
    }

    @AfterEach
    void clearCache() {
        McpToolProvider.TOOL_CATALOG_CACHE.clear();
    }

    // ── GET /mcp → 405 ───────────────────────────────────────────────────────

    @Test
    void get_mcp_returns405() throws Exception {
        mockMvc.perform(get("/mcp"))
                .andExpect(status().isMethodNotAllowed());
    }

    // ── Notifications (no id) → 202 ───────────────────────────────────────────

    @Test
    void notification_missingId_returns202NoContent() throws Exception {
        String body = """
                {"jsonrpc":"2.0","method":"notifications/initialized"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted())
                .andExpect(content().string(""));
    }

    @Test
    void notification_nullId_returns202NoContent() throws Exception {
        String body = """
                {"jsonrpc":"2.0","method":"notifications/foo","id":null}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isAccepted());
    }

    // ── initialize ────────────────────────────────────────────────────────────

    @Test
    void initialize_returns200WithProtocolVersion() throws Exception {
        String body = """
                {
                  "jsonrpc": "2.0",
                  "id": 1,
                  "method": "initialize",
                  "params": {
                    "protocolVersion": "2024-11-05",
                    "clientInfo": { "name": "test-client" }
                  }
                }
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.result.protocolVersion").value("2024-11-05"))
                .andExpect(jsonPath("$.result.serverInfo.name").value("mcp-server"))
                .andExpect(jsonPath("$.result.capabilities.tools").exists())
                .andExpect(header().exists("Mcp-Session-Id"));
    }

    @Test
    void initialize_assignsNewSessionIdOnEachCall() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}
                """;
        var r1 = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();
        var r2 = mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andReturn();

        String sid1 = r1.getResponse().getHeader("Mcp-Session-Id");
        String sid2 = r2.getResponse().getHeader("Mcp-Session-Id");
        assertThat(sid1).isNotNull();
        assertThat(sid2).isNotNull();
        assertThat(sid1).isNotEqualTo(sid2);
    }

    @Test
    void initialize_withoutParams_usesDefaults() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":"x","method":"initialize"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.protocolVersion").value("2024-11-05"));
    }

    // ── ping ──────────────────────────────────────────────────────────────────

    @Test
    void ping_returnsEmptyResult() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":42,"method":"ping"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(42))
                .andExpect(jsonPath("$.result").isMap())
                .andExpect(jsonPath("$.result", anEmptyMap()));
    }

    // ── tools/list ────────────────────────────────────────────────────────────

    @Test
    void toolsList_delegatesToProvider() throws Exception {
        ObjectNode toolInfo = F.objectNode();
        toolInfo.putArray("tools").add(
                F.objectNode().put("name", "generate_image").put("description", "Makes images"));
        when(toolProvider.getToolInfo()).thenReturn(toolInfo);

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.tools[0].name").value("generate_image"));

        verify(toolProvider).getToolInfo();
    }

    @Test
    void toolsList_returnsJsonrpcEnvelope() throws Exception {
        ObjectNode toolInfo = F.objectNode();
        toolInfo.putArray("tools").addObject().put("name", "t").put("description", "d");
        when(toolProvider.getToolInfo()).thenReturn(toolInfo);

        String body = """
                {"jsonrpc":"2.0","id":"list-1","method":"tools/list"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value("list-1"))
                .andExpect(jsonPath("$.result").exists());
    }

    // ── tools/call — success ──────────────────────────────────────────────────

    @Test
    void toolsCall_success_returnsContentAndIsErrorFalse() throws Exception {
        ArrayNode content = F.arrayNode().add(
                F.objectNode().put("type", "text").put("text", "image generated"));
        when(toolProvider.dispatchToolCall(eq("generate_image"), any(JsonNode.class), anyString()))
                .thenReturn(content);

        String body = """
                {
                  "jsonrpc": "2.0", "id": 1, "method": "tools/call",
                  "params": {
                    "name": "generate_image",
                    "arguments": { "prompt": "sunset" }
                  }
                }
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Mcp-Session-Id", "session-abc")
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(false))
                .andExpect(jsonPath("$.result.content[0].text").value("image generated"));
    }

    @Test
    void toolsCall_withSessionId_usesItAsMemoryKeyPrefix() throws Exception {
        String[] capturedKey = {null};
        when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
                .thenAnswer(inv -> {
                    capturedKey[0] = inv.getArgument(2);
                    return F.arrayNode();
                });

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"t","arguments":{}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Mcp-Session-Id", "my-session")
                        .content(body))
                .andExpect(status().isOk());

        assertThat(capturedKey[0]).startsWith("mcp:my-session");
    }

    @Test
    void toolsCall_withoutSessionId_generatesMemoryKey() throws Exception {
        String[] capturedKey = {null};
        when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
                .thenAnswer(inv -> {
                    capturedKey[0] = inv.getArgument(2);
                    return F.arrayNode();
                });

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"t","arguments":{}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))  // no session header
                .andExpect(status().isOk());

        assertThat(capturedKey[0]).startsWith("mcp:");
        assertThat(capturedKey[0]).hasSizeGreaterThan(4); // "mcp:" + UUID
    }

    @Test
    void toolsCall_withBlankSessionId_generatesMemoryKey() throws Exception {
        String[] capturedKey = {null};
        when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
                .thenAnswer(inv -> { capturedKey[0] = inv.getArgument(2); return F.arrayNode(); });

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"t","arguments":{}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Mcp-Session-Id", "   ")  // blank, not null
                        .content(body))
                .andExpect(status().isOk());

        assertThat(capturedKey[0]).startsWith("mcp:");
    }

    // ── tools/call — failure ──────────────────────────────────────────────────

    @Test
    void toolsCall_toolThrows_returnsIsErrorTrueWithMessage() throws Exception {
        when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
                .thenThrow(new RuntimeException("generation failed"));

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",
                 "params":{"name":"bad_tool","arguments":{}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].text")
                        .value(containsString("generation failed")));
    }

    @Test
    void toolsCall_toolThrowsCheckedException_returnsIsErrorTrue() throws Exception {
        when(toolProvider.dispatchToolCall(anyString(), any(), anyString()))
                .thenThrow(new Exception("checked error"));

        String body = """
                {"jsonrpc":"2.0","id":2,"method":"tools/call",
                 "params":{"name":"t","arguments":{}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.result.isError").value(true))
                .andExpect(jsonPath("$.result.content[0].type").value("text"));
    }

    // ── Unknown method → error ─────────────────────────────────────────────────

    @Test
    void unknownMethod_returnsJsonRpcError32601() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":1,"method":"unknown/method"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32601))
                .andExpect(jsonPath("$.error.message").value(containsString("unknown/method")));
    }

    @Test
    void unknownMethod_errorResponseHasCorrectId() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":"err-id","method":"bad"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.id").value("err-id"))
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.error").exists())
                .andExpect(jsonPath("$.result").doesNotExist());
    }

    // ── ID types ──────────────────────────────────────────────────────────────

    @Test
    void numericId_isPreservedInResponse() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":99,"method":"ping"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.id").value(99));
    }

    @Test
    void stringId_isPreservedInResponse() throws Exception {
        String body = """
                {"jsonrpc":"2.0","id":"req-abc","method":"ping"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.id").value("req-abc"));
    }

    // ── prompts/list ──────────────────────────────────────────────────────────

    @Test
    void promptsList_delegatesToProvider() throws Exception {
        ObjectNode promptInfo = F.objectNode();
        promptInfo.putArray("prompts")
                  .addObject().put("name", "generate_image").put("description", "Generates an image.");
        when(toolProvider.getPromptInfo()).thenReturn(promptInfo);

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"prompts/list"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.prompts[0].name").value("generate_image"));
        verify(toolProvider).getPromptInfo();
    }

    @Test
    void promptsList_returnsJsonrpcEnvelope() throws Exception {
        ObjectNode pi = F.objectNode(); pi.putArray("prompts").addObject().put("name", "t");
        when(toolProvider.getPromptInfo()).thenReturn(pi);
        String body = """
                {"jsonrpc":"2.0","id":"x","method":"prompts/list"}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(jsonPath("$.jsonrpc").value("2.0"))
                .andExpect(jsonPath("$.id").value("x"))
                .andExpect(jsonPath("$.result").exists());
    }

    // ── prompts/get ───────────────────────────────────────────────────────────

    @Test
    void promptsGet_success_returnsMessages() throws Exception {
        ObjectNode promptResult = F.objectNode().put("description", "Generates an image.");
        promptResult.putArray("messages").addObject()
                    .put("role", "user")
                    .putObject("content").put("type", "text").put("text", "generate_image: a sunset");
        when(toolProvider.getPrompt(eq("generate_image"), any())).thenReturn(promptResult);

        String body = """
                {"jsonrpc":"2.0","id":1,"method":"prompts/get",
                 "params":{"name":"generate_image","arguments":{"prompt":"a sunset"}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.result.description").value("Generates an image."))
                .andExpect(jsonPath("$.result.messages[0].role").value("user"));
    }

    @Test
    void promptsGet_unknownPrompt_returnsError32602() throws Exception {
        when(toolProvider.getPrompt(eq("no_such"), any()))
                .thenThrow(new IllegalArgumentException("Unknown prompt: no_such"));

        String body = """
                {"jsonrpc":"2.0","id":2,"method":"prompts/get",
                 "params":{"name":"no_such","arguments":{}}}
                """;
        mockMvc.perform(post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.error.code").value(-32602))
                .andExpect(jsonPath("$.error.message").value(containsString("no_such")));
    }

    // ── Constructor / wiring ──────────────────────────────────────────────────

    @Test
    void constructor_acceptsMcpToolProvider() {
        // verify McpController can be constructed (Spring wiring sanity check)
        var controller = new McpController(toolProvider);
        assertThat(controller).isNotNull();
    }
}
