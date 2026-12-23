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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.DefaultMcpClient;
import dev.langchain4j.mcp.client.McpApplicationErrorException;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpGetPromptResult;
import dev.langchain4j.mcp.client.McpPrompt;
import dev.langchain4j.mcp.client.McpTextContent;
import dev.langchain4j.mcp.client.transport.http.StreamableHttpMcpTransport;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import dev.langchain4j.service.tool.ToolExecutionResult;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * End-to-end tests of the Streamable HTTP transport on a real Tomcat: LangChain4j's MCP client (the
 * one Ai-router's mcpclient uses) for protocol compatibility, raw HTTP for the transport security
 * rules.
 */
@SpringBootTest(
    classes = McpHttpIntegrationTest.App.class,
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "mcp.server.allowed-origins=https://app.example.com, http://lan-host:*")
class McpHttpIntegrationTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String ACCEPT_BOTH = "application/json, text/event-stream";

  @Configuration
  @EnableAutoConfiguration
  static class App {
    @Bean
    TestTools testTools() {
      return new TestTools();
    }
  }

  @LocalServerPort int port;

  @Autowired TestTools tools;

  private final HttpClient http = HttpClient.newHttpClient();
  private final List<McpClient> clients = new ArrayList<>();

  @AfterEach
  void closeClients() throws Exception {
    for (final McpClient client : clients) {
      client.close();
    }
  }

  private String url() {
    return "http://localhost:" + port + "/mcp";
  }

  private McpClient client(final String protocolVersion) {
    final DefaultMcpClient.Builder builder =
        new DefaultMcpClient.Builder()
            .key("test")
            .transport(new StreamableHttpMcpTransport.Builder().url(url()).build());
    if (protocolVersion != null) {
      builder.protocolVersion(protocolVersion);
    }
    final McpClient client = builder.build();
    clients.add(client);
    return client;
  }

  private static ToolExecutionRequest call(final String name, final String arguments) {
    return ToolExecutionRequest.builder().id("1").name(name).arguments(arguments).build();
  }

  // ── LangChain4j client ────────────────────────────────────────────────────

  @ParameterizedTest
  @ValueSource(strings = {"", "2025-11-25", "2025-06-18", "2025-03-26"})
  void langchain4jClientListsAndCallsTools(final String version) {
    final McpClient client = client(version.isEmpty() ? null : version);

    final List<ToolSpecification> specs = client.listTools();
    assertThat(specs)
        .extracting(ToolSpecification::name)
        .containsExactly("echo", "add", "fail", "flagged", "slow");

    final ToolExecutionResult echo = client.executeTool(call("echo", "{\"text\":\"hi\"}"));
    assertThat(echo.isError()).isFalse();
    assertThat(echo.resultText()).isEqualTo("echo: hi");
  }

  @Test
  void toolSchemasCarryTypedParametersAndRequiredList() {
    final ToolSpecification add =
        client(null).listTools().stream().filter(t -> "add".equals(t.name())).findFirst().get();

    final JsonObjectSchema params = add.parameters();
    assertThat(params.properties().get("a")).isInstanceOf(JsonIntegerSchema.class);
    assertThat(params.properties().get("b")).isInstanceOf(JsonIntegerSchema.class);
    assertThat(params.properties().get("negate")).isInstanceOf(JsonBooleanSchema.class);
    assertThat(params.properties().get("scale")).isInstanceOf(JsonNumberSchema.class);
    assertThat(params.required()).containsExactly("a", "b");
    assertThat(add.description()).isEqualTo("Adds two integers.");

    final ToolSpecification echo =
        client(null).listTools().stream().filter(t -> "echo".equals(t.name())).findFirst().get();
    assertThat(echo.parameters().properties().get("text")).isInstanceOf(JsonStringSchema.class);
  }

  @Test
  void typedArgumentsReachTheTool() {
    final ToolExecutionResult result =
        client(null).executeTool(call("add", "{\"a\":2,\"b\":3,\"negate\":true}"));
    assertThat(result.isError()).isFalse();
    assertThat(result.resultText()).isEqualTo("sum: -5");
  }

  @Test
  void thrownExceptionIsReportedAsIsError() {
    // LangChain4j surfaces an isError:true result carrying text as McpApplicationErrorException.
    final McpClient client = client(null);
    assertThatThrownBy(() -> client.executeTool(call("fail", "{}")))
        .isInstanceOf(McpApplicationErrorException.class)
        .hasMessage("Tool execution failed: boom");
  }

  @Test
  void toolErrorsFlagIsReportedAsIsErrorAndStripped() throws Exception {
    final McpClient client = client(null);
    assertThatThrownBy(() -> client.executeTool(call("flagged", "{}")))
        .isInstanceOf(McpApplicationErrorException.class)
        .hasMessage("relayed failure");

    // On the wire: isError true, and the ToolErrors marker is not leaked into the block.
    final String session = initialize();
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"flagged\"}}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", session));
    final JsonNode result = events(response.body()).getFirst().path("result");
    assertThat(result.path("isError").asBoolean()).isTrue();
    assertThat(result.path("content").get(0).has("isError")).isFalse();
  }

  @Test
  void memoryKeyIsTheSessionId() {
    final McpClient client = client(null);
    client.executeTool(call("echo", "{\"text\":\"one\"}"));
    client.executeTool(call("echo", "{\"text\":\"two\"}"));
    final List<String> keys =
        tools.memoryKeys.subList(tools.memoryKeys.size() - 2, tools.memoryKeys.size());
    assertThat(keys.get(0)).startsWith("mcp:").hasSizeGreaterThan(10).isEqualTo(keys.get(1));
  }

  @Test
  void langchain4jClientListsAndGetsPrompts() {
    final McpClient client = client(null);
    assertThat(client.listPrompts()).extracting(McpPrompt::name).contains("echo", "add");

    final McpGetPromptResult prompt = client.getPrompt("echo", Map.of("text", "hello"));
    assertThat(((McpTextContent) prompt.messages().getFirst().content()).text())
        .isEqualTo("Use echo: hello");
  }

  // ── Raw HTTP: lifecycle, negotiation, sessions ────────────────────────────

  private HttpResponse<String> post(
      final String body, final Function<HttpRequest.Builder, HttpRequest.Builder> headers)
      throws Exception {
    final HttpRequest.Builder builder =
        HttpRequest.newBuilder(URI.create(url()))
            .timeout(Duration.ofSeconds(20))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    return http.send(headers.apply(builder).build(), HttpResponse.BodyHandlers.ofString());
  }

  private static String initializeBody(final String version) {
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{"
        + "\"protocolVersion\":\""
        + version
        + "\",\"capabilities\":{},\"clientInfo\":{\"name\":\"raw\",\"version\":\"1\"}}}";
  }

  /** Initializes a session and returns its id. */
  private String initialize() throws Exception {
    final HttpResponse<String> response =
        post(initializeBody("2025-11-25"), b -> b.header("Accept", ACCEPT_BOTH));
    assertThat(response.statusCode()).isEqualTo(200);
    final String session = response.headers().firstValue("Mcp-Session-Id").orElseThrow();
    final HttpResponse<String> initialized =
        post(
            "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", session));
    assertThat(initialized.statusCode()).isEqualTo(202);
    return session;
  }

  /** The JSON-RPC messages of an SSE response body, in order. */
  private static List<JsonNode> events(final String body) throws Exception {
    final List<JsonNode> events = new ArrayList<>();
    for (final String line : body.split("\n")) {
      if (line.startsWith("data:")) {
        events.add(MAPPER.readTree(line.substring(5).strip()));
      }
    }
    return events;
  }

  /** Asserts a transport error is a small JSON-RPC error object, not a serialized exception. */
  static void assertJsonRpcError(
      final HttpResponse<String> response, final int status, final int code, final String message)
      throws Exception {
    assertThat(response.statusCode()).isEqualTo(status);
    assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("application/json");
    assertThat(response.body()).doesNotContain("stackTrace", "Exception", "java.");
    final JsonNode body = MAPPER.readTree(response.body());
    final List<String> fields = new ArrayList<>();
    body.fieldNames().forEachRemaining(fields::add);
    assertThat(fields).containsExactlyInAnyOrder("jsonrpc", "error", "id");
    assertThat(body.path("jsonrpc").asText()).isEqualTo("2.0");
    assertThat(body.path("id").isNull()).isTrue();
    assertThat(body.path("error").path("code").asInt()).isEqualTo(code);
    if (message != null) {
      assertThat(body.path("error").path("message").asText()).isEqualTo(message);
    }
  }

  @Test
  void malformedJsonIsAParseError() throws Exception {
    final HttpResponse<String> response = post("{not json", b -> b.header("Accept", ACCEPT_BOTH));
    assertJsonRpcError(response, 400, -32700, "Parse error");
  }

  @Test
  void deleteOfAnUnknownSessionIsAJsonRpcError() throws Exception {
    final HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(url()))
                .header("Mcp-Session-Id", "gone")
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertJsonRpcError(response, 404, -32001, "Session not found");
  }

  @Test
  void deleteWithoutSessionIsAJsonRpcError() throws Exception {
    final HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(url())).DELETE().build(),
            HttpResponse.BodyHandlers.ofString());
    assertJsonRpcError(response, 400, -32600, null);
  }

  @Test
  void initializeAdvertisesOnlyImplementedCapabilitiesAndServerInfo() throws Exception {
    final HttpResponse<String> response =
        post(initializeBody("2025-11-25"), b -> b.header("Accept", ACCEPT_BOTH));
    final JsonNode result = MAPPER.readTree(response.body()).path("result");
    assertThat(result.path("protocolVersion").asText()).isEqualTo("2025-11-25");
    assertThat(result.path("serverInfo").path("name").asText()).isEqualTo("test-server");
    assertThat(result.path("serverInfo").path("version").asText()).isEqualTo("9.9.9");
    final List<String> caps = new ArrayList<>();
    result.path("capabilities").fieldNames().forEachRemaining(caps::add);
    // logging is implemented by the SDK itself (logging/setLevel); nothing else is advertised.
    assertThat(caps).containsExactlyInAnyOrder("tools", "prompts", "logging");
  }

  @Test
  void unsupportedProtocolVersionIsAnsweredWithTheLatest() throws Exception {
    for (final String requested : List.of("2024-11-05", "1999-01-01")) {
      final HttpResponse<String> response =
          post(initializeBody(requested), b -> b.header("Accept", ACCEPT_BOTH));
      assertThat(MAPPER.readTree(response.body()).path("result").path("protocolVersion").asText())
          .isEqualTo("2025-11-25");
    }
  }

  @Test
  void requestWithoutSessionIdIsRejected() throws Exception {
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
            b -> b.header("Accept", ACCEPT_BOTH));
    assertJsonRpcError(
        response, 400, -32600, "Bad Request: Session ID required in mcp-session-id header");
  }

  @Test
  void requestWithUnknownSessionIdIs404() throws Exception {
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", "no-such-session"));
    assertJsonRpcError(response, 404, -32001, "Session not found");
  }

  @Test
  void deletedSessionIsGone() throws Exception {
    final String session = initialize();
    final HttpResponse<String> deleted =
        http.send(
            HttpRequest.newBuilder(URI.create(url()))
                .header("Mcp-Session-Id", session)
                .DELETE()
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(deleted.statusCode()).isEqualTo(200);
    final HttpResponse<String> after =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ping\"}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", session));
    assertJsonRpcError(after, 404, -32001, "Session not found");
  }

  @Test
  void acceptMustListBothMediaTypes() throws Exception {
    final HttpResponse<String> response =
        post(initializeBody("2025-11-25"), b -> b.header("Accept", "application/json"));
    assertJsonRpcError(response, 400, -32600, null);
  }

  @Test
  void nonJsonBodyIs415() throws Exception {
    final HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(url()))
                .header("Accept", ACCEPT_BOTH)
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("hello"))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    assertJsonRpcError(
        response, 415, -32600, "Unsupported Media Type: Content-Type must be application/json");
  }

  @Test
  void getIs405() throws Exception {
    final HttpResponse<String> response =
        http.send(
            HttpRequest.newBuilder(URI.create(url())).header("Accept", "text/event-stream").build(),
            HttpResponse.BodyHandlers.ofString());
    assertThat(response.statusCode()).isEqualTo(405);
  }

  @Test
  void requestStreamStartsWithCommentAndCarriesProgressForAClientToken() throws Exception {
    final String session = initialize();
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\","
                + "\"arguments\":{},\"_meta\":{\"progressToken\":\"tok-1\"}}}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", session));

    assertThat(response.headers().firstValue("Content-Type").orElse(""))
        .startsWith("text/event-stream");
    assertThat(response.body()).startsWith(": stream-start\n\n");
    final List<JsonNode> events = events(response.body());
    assertThat(events).hasSize(3);
    assertThat(events.get(0).path("method").asText()).isEqualTo("notifications/progress");
    assertThat(events.get(0).path("params").path("progressToken").asText()).isEqualTo("tok-1");
    assertThat(events.get(0).path("params").path("progress").asDouble()).isEqualTo(1.0);
    assertThat(events.get(0).path("params").path("message").asText()).isEqualTo("working");
    assertThat(events.get(1).path("params").path("progress").asDouble()).isEqualTo(2.0);
    assertThat(events.get(2).path("id").asInt()).isEqualTo(7);
    assertThat(events.get(2).path("result").path("content").get(0).path("text").asText())
        .isEqualTo("done");
  }

  @Test
  void noProgressWithoutAClientToken() throws Exception {
    final String session = initialize();
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\",\"params\":{\"name\":\"slow\","
                + "\"arguments\":{}}}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", session));
    final List<JsonNode> events = events(response.body());
    assertThat(events).hasSize(1);
    assertThat(events.getFirst().path("id").asInt()).isEqualTo(8);
  }

  @Test
  void unknownPromptIsInvalidParams() throws Exception {
    final String session = initialize();
    final HttpResponse<String> response =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"prompts/get\",\"params\":{\"name\":\"nope\"}}",
            b -> b.header("Accept", ACCEPT_BOTH).header("Mcp-Session-Id", session));
    final JsonNode error = events(response.body()).getFirst().path("error");
    assertThat(error.path("code").asInt()).isEqualTo(-32602);
  }

  // ── Raw HTTP: Origin validation ───────────────────────────────────────────

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://localhost",
        "http://localhost:6274",
        "https://127.0.0.1:8443",
        "http://[::1]:3000",
        "https://app.example.com",
        "http://lan-host:8080"
      })
  void allowedOriginsAreAccepted(final String origin) throws Exception {
    final HttpResponse<String> response =
        post(
            initializeBody("2025-11-25"),
            b -> b.header("Accept", ACCEPT_BOTH).header("Origin", origin));
    assertThat(response.statusCode()).isEqualTo(200);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://evil.example.com",
        "http://localhost.evil.com",
        "https://app.example.com:8443",
        "null"
      })
  void foreignOriginsAreRejected(final String origin) throws Exception {
    final HttpResponse<String> response =
        post(
            initializeBody("2025-11-25"),
            b -> b.header("Accept", ACCEPT_BOTH).header("Origin", origin));
    assertJsonRpcError(response, 403, -32000, "Forbidden: Origin not allowed");
  }
}
