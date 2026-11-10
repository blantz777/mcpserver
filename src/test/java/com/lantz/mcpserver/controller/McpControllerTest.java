package com.lantz.mcpserver.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.lantz.mcpserver.service.McpService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class McpControllerTest {

  private final McpService service = mock(McpService.class);
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new McpController(service)).build();

  @Test
  void postAndDeleteAreHandedToTheService() throws Exception {
    mvc.perform(post("/mcp").content("{}")).andExpect(status().isOk());
    mvc.perform(delete("/mcp")).andExpect(status().isOk());
    verify(service, times(2)).handle(any(HttpServletRequest.class), any(HttpServletResponse.class));
  }

  @Test
  void getIsMethodNotAllowed() throws Exception {
    mvc.perform(get("/mcp")).andExpect(status().isMethodNotAllowed());
  }
}
