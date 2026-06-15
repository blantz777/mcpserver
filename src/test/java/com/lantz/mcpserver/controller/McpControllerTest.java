package com.lantz.mcpserver.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.service.McpService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

@ExtendWith(MockitoExtension.class)
class McpControllerTest {

  private static final JsonNodeFactory F = JsonNodeFactory.instance;

  @Mock private McpService service;

  private MockMvc mockMvc;

  @BeforeEach
  void setUp() {
    McpController controller = new McpController(service);
    mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
  }

  // ── GET /mcp → 405 ───────────────────────────────────────────────────────

  @Test
  void get_mcp_returns405() throws Exception {
    mockMvc.perform(get("/mcp")).andExpect(status().isMethodNotAllowed());
  }

  // ── POST /mcp → delegates to McpService ──────────────────────────────────

  @Test
  void post_mcp_delegatesBodyAndSessionIdToService() {
    ObjectNode response = F.objectNode().put("jsonrpc", "2.0");
    when(service.handleJsonRpc(any(), eq("my-session"))).thenReturn(ResponseEntity.ok(response));

    assertAll(
        () ->
            mockMvc
                .perform(
                    post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("Mcp-Session-Id", "my-session")
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk()),
        () -> verify(service).handleJsonRpc(any(), eq("my-session")));
  }

  @Test
  void post_mcp_passesNullSessionIdWhenHeaderAbsent() {
    ObjectNode response = F.objectNode().put("jsonrpc", "2.0");
    when(service.handleJsonRpc(any(), isNull())).thenReturn(ResponseEntity.ok(response));

    assertAll(
        () ->
            mockMvc
                .perform(
                    post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk()),
        () -> verify(service).handleJsonRpc(any(), isNull()));
  }

  @Test
  void post_mcp_returnsServiceResponseVerbatim() throws Exception {
    ObjectNode body = F.objectNode().put("jsonrpc", "2.0").put("id", 7).put("result", "ok");
    when(service.handleJsonRpc(any(), any())).thenReturn(ResponseEntity.ok(body));

    mockMvc
        .perform(
            post("/mcp")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(7));
  }

  // ── SSE path: tools/call + Accept: text/event-stream ─────────────────────

  @Test
  void post_mcp_toolsCall_withSseAccept_delegatesToHandleToolsCallSse() throws Exception {
    doNothing().when(service).handleToolsCallSse(any(), isNull(), any());

    assertAll(
        () ->
            mockMvc
                .perform(
                    post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.TEXT_EVENT_STREAM, MediaType.APPLICATION_JSON)
                        .content(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"t\",\"arguments\":{}}}"))
                .andExpect(status().isOk()),
        () -> verify(service).handleToolsCallSse(any(), isNull(), any()),
        () -> verify(service, never()).handleJsonRpc(any(), any()));
  }

  @Test
  void post_mcp_nonToolsCall_withSseAccept_delegatesToHandleJsonRpc() {
    ObjectNode response = F.objectNode().put("jsonrpc", "2.0");
    when(service.handleJsonRpc(any(), isNull())).thenReturn(ResponseEntity.ok(response));

    assertAll(
        () ->
            mockMvc
                .perform(
                    post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM)
                        .content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
                .andExpect(status().isOk()),
        () -> verify(service).handleJsonRpc(any(), isNull()),
        () -> verify(service, never()).handleToolsCallSse(any(), any(), any()));
  }

  @Test
  void post_mcp_toolsCall_withoutSseAccept_delegatesToHandleJsonRpc() {
    ObjectNode response = F.objectNode().put("jsonrpc", "2.0");
    when(service.handleJsonRpc(any(), isNull())).thenReturn(ResponseEntity.ok(response));

    assertAll(
        () ->
            mockMvc
                .perform(
                    post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"t\",\"arguments\":{}}}"))
                .andExpect(status().isOk()),
        () -> verify(service).handleJsonRpc(any(), isNull()),
        () -> verify(service, never()).handleToolsCallSse(any(), any(), any()));
  }

  @Test
  void post_mcp_toolsCall_withNonSseAccept_delegatesToHandleJsonRpc() {
    // tools/call with a present-but-non-SSE Accept header exercises the
    // accept.contains("text/event-stream") == false branch (vs the absent-header / null branch).
    ObjectNode response = F.objectNode().put("jsonrpc", "2.0");
    when(service.handleJsonRpc(any(), isNull())).thenReturn(ResponseEntity.ok(response));

    assertAll(
        () ->
            mockMvc
                .perform(
                    post("/mcp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .content(
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"t\",\"arguments\":{}}}"))
                .andExpect(status().isOk()),
        () -> verify(service).handleJsonRpc(any(), isNull()),
        () -> verify(service, never()).handleToolsCallSse(any(), any(), any()));
  }

  // ── Constructor ───────────────────────────────────────────────────────────

  @Test
  void constructor_acceptsMcpService() {
    assertThat(new McpController(service)).isNotNull();
  }
}
