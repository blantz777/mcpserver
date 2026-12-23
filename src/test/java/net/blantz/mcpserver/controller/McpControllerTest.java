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
package net.blantz.mcpserver.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.blantz.mcpserver.service.McpService;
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
