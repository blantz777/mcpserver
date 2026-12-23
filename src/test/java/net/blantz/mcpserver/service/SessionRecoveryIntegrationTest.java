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
package net.blantz.mcpserver.service;

import static net.blantz.mcpserver.service.McpHttpIntegrationTest.assertJsonRpcError;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import net.blantz.mcpserver.controller.McpController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@code mcp.server.session-recovery}: a server "restart" is simulated by swapping the {@link
 * McpService} behind {@code /mcp} for a fresh instance, which knows none of the old sessions.
 */
@SpringBootTest(
    classes = SessionRecoveryIntegrationTest.App.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionRecoveryIntegrationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String ACCEPT_BOTH = "application/json, text/event-stream";

  /** Delegates to a replaceable service, standing in for successive server processes. */
  static final class SwitchableService extends McpService {
    volatile McpService target;

    SwitchableService(final TestTools tools) {
      super(tools);
    }

    @Override
    public void handle(final HttpServletRequest request, final HttpServletResponse response)
        throws ServletException, IOException {
      target.handle(request, response);
    }
  }

  @Configuration
  @EnableAutoConfiguration
  static class App {
    @Bean
    TestTools testTools() {
      return new TestTools();
    }

    @Bean
    SwitchableService switchableService(final TestTools tools) {
      return new SwitchableService(tools);
    }

    @Bean
    McpController mcpController(final SwitchableService service) {
      return new McpController(service);
    }
  }

  @LocalServerPort int port;

  @Autowired SwitchableService service;

  @Autowired TestTools tools;

  private final HttpClient http = HttpClient.newHttpClient();

  @BeforeEach
  void start() {
    service.target = new McpService(tools, List.of(), true);
  }

  @AfterEach
  void stop() {
    service.target.close();
  }

  /** Replaces the running service with a new one, as a process restart would. */
  private McpService restart(final boolean recovery) {
    service.target.close();
    service.target = new McpService(tools, List.of(), recovery);
    return service.target;
  }

  private String url() {
    return "http://localhost:" + port + "/mcp";
  }

  private HttpResponse<String> post(final String body, final String session) throws Exception {
    final HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url()))
            .header("Content-Type", "application/json")
            .header("Accept", ACCEPT_BOTH)
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (session != null) {
      builder.header("Mcp-Session-Id", session);
    }
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
  }

  private String initialize() throws Exception {
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
                + "\"protocolVersion\":\"2025-06-18\",\"capabilities\":{},"
                + "\"clientInfo\":{\"name\":\"raw\",\"version\":\"1\"}}}",
            null);
    final String session = response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}", session);
    return session;
  }

  private static String echo(final int id, final String text) {
    return "{\"jsonrpc\":\"2.0\",\"id\":"
        + id
        + ",\"method\":\"tools/call\",\"params\":{\"name\":\"echo\",\"arguments\":{\"text\":\""
        + text
        + "\"}}}";
  }

  private static JsonNode lastEvent(final String sseBody) throws Exception {
    JsonNode last = null;
    for (final String line : sseBody.split("\n")) {
      if (line.startsWith("data:")) {
        last = MAPPER.readTree(line.substring(5).strip());
      }
    }
    return last;
  }

  @Test
  void unknownSessionIsServedOnARecoveredSession() throws Exception {
    final String session = initialize();
    final McpService restarted = restart(true);

    final HttpResponse<String> first = post(echo(2, "after restart"), session);
    assertThat(first.statusCode()).isEqualTo(200);
    final JsonNode result = lastEvent(first.body());
    assertThat(result.path("id").asInt()).isEqualTo(2);
    assertThat(result.path("result").path("content").get(0).path("text").asText())
        .isEqualTo("echo: after restart");

    // Further requests reuse the same recovered session (one WARN, one session).
    assertThat(post(echo(3, "again"), session).statusCode()).isEqualTo(200);
    assertThat(post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/x\"}", session).statusCode())
        .isEqualTo(202);
    assertThat(restarted.recoveredSessionCount()).isEqualTo(1);
    final List<String> keys = tools.memoryKeys;
    assertThat(keys.get(keys.size() - 1)).isEqualTo(keys.get(keys.size() - 2));
  }

  @Test
  void deletingARecoveredSessionForgetsItAndNotificationsRecoverToo() throws Exception {
    final String session = initialize();
    final McpService restarted = restart(true);
    assertThat(post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/x\"}", session).statusCode())
        .isEqualTo(202);
    assertThat(restarted.recoveredSessionCount()).isEqualTo(1);

    final HttpResponse<String> deleted =
        http.send(
            HttpRequest.newBuilder(URI.create(url()))
                .header("Mcp-Session-Id", session)
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(deleted.statusCode()).isEqualTo(200);
    assertThat(restarted.recoveredSessionCount()).isZero();
  }

  @Test
  void missingSessionHeaderIsStill400() throws Exception {
    assertJsonRpcError(
        post(echo(2, "x"), null),
        400,
        -32600,
        "Bad Request: Session ID required in mcp-session-id header");
  }

  @Test
  void otherErrorsAreNotRecoveredFrom() throws Exception {
    final String session = initialize();
    restart(true);
    assertJsonRpcError(post("{broken", session), 400, -32700, "Parse error");
  }

  @Test
  void withoutRecoveryAnUnknownSessionIs404() throws Exception {
    final String session = initialize();
    restart(false);
    assertJsonRpcError(post(echo(2, "x"), session), 404, -32001, "Session not found");
  }

  @Test
  void langchain4jClientSurvivesARestartWithoutReinitializing() throws Exception {
    final McpClient client =
        new DefaultMcpClient.Builder()
            .key("restart")
            .transport(new StreamableHttpMcpTransport.Builder().url(url()).build())
            .build();
    try {
      final ToolExecutionRequest call =
          ToolExecutionRequest.builder()
              .id("1")
              .name("echo")
              .arguments("{\"text\":\"hi\"}")
              .build();
      assertThat(client.executeTool(call).resultText()).isEqualTo("echo: hi");

      final McpService restarted = restart(true);
      assertThat(client.executeTool(call).resultText()).isEqualTo("echo: hi");
      assertThat(client.listTools()).hasSize(5);
      // Served on a recovered session: the client never saw a 404, so it did not re-initialize.
      assertThat(restarted.recoveredSessionCount()).isEqualTo(1);
    } finally {
      client.close();
    }
  }

  @Test
  void aRecoveredSessionThatDisappearsIsRecoveredAgain() throws Exception {
    final String session = initialize();
    final McpService restarted = restart(true);
    assertThat(post(echo(2, "a"), session).statusCode()).isEqualTo(200);
    final String serverSession = tools.memoryKeys.getLast().substring("mcp:".length());
    assertThat(serverSession).isNotEqualTo(session);

    // End the stand-in server session behind the client's back.
    final HttpResponse<String> deleted =
        http.send(
            HttpRequest.newBuilder(URI.create(url()))
                .header("Mcp-Session-Id", serverSession)
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(deleted.statusCode()).isEqualTo(200);

    assertThat(post(echo(3, "b"), session).statusCode()).isEqualTo(200);
    assertThat(tools.memoryKeys.getLast()).isNotEqualTo("mcp:" + serverSession);
    assertThat(restarted.recoveredSessionCount()).isEqualTo(1);
  }

  @Test
  void blankSessionHeaderIsNotRecovered() throws Exception {
    assertJsonRpcError(post(echo(2, "x"), " "), 400, -32600, null);
  }

  @Test
  void longAndOddSessionIdsAreRecoveredAndLoggedSafely() throws Exception {
    final String odd = "x".repeat(100) + "<script>";
    assertThat(post(echo(2, "odd"), odd).statusCode()).isEqualTo(200);
    assertThat(service.target.recoveredSessionCount()).isEqualTo(1);
  }
}
