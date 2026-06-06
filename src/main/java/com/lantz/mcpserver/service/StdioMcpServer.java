package com.lantz.mcpserver.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcpserver.config.McpAutoConfiguration;
import com.lantz.mcpserver.config.McpToolProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.CommandLineRunner;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.util.UUID;

/**
 * MCP stdio transport.
 *
 * <p>Implements the MCP stdio variant: an MCP client (e.g. Claude Code) launches
 * this JAR as a subprocess and communicates via stdin/stdout using newline-delimited
 * JSON-RPC 2.0. No HTTP port is required.</p>
 *
 * <p>Registered automatically by {@link McpAutoConfiguration} when Spring MVC
 * ({@code DispatcherServlet}) is absent from the classpath — i.e. in a
 * {@code spring.main.web-application-type=none} Spring Boot application. As a
 * {@link CommandLineRunner} it starts the read loop immediately after the Spring
 * context is ready and blocks until the client closes stdin (EOF).</p>
 *
 * <p>All tool logic is delegated to the injected {@link McpToolProvider}.</p>
 */
public class StdioMcpServer implements CommandLineRunner {

    private static final Logger log = LoggerFactory.getLogger(StdioMcpServer.class);

    private final McpToolProvider tools;
    private final ObjectMapper    mapper = new ObjectMapper();

    /**
     * Creates a stdio server backed by the given tool provider.
     *
     * @param tools the {@link McpToolProvider} whose tools are exposed over stdin/stdout
     */
    public StdioMcpServer(McpToolProvider tools) {
        this.tools = tools;
    }

    /** Invoked by Spring Boot after context startup — blocks until stdin is closed. */
    @Override
    public void run(String... args) {
        log.info("StdioMcpServer started — reading JSON-RPC from stdin");
        try (BufferedReader in  = new BufferedReader(new InputStreamReader(System.in));
             PrintWriter    out = new PrintWriter(System.out, true)) {

            String line;
            while ((line = in.readLine()) != null) {
                if (line.isBlank()) continue;
                String response = handle(line);
                if (response != null) {
                    out.println(response);
                }
            }
        } catch (Exception e) {
            log.error("StdioMcpServer fatal error", e);
        }
        log.info("StdioMcpServer stopped — stdin closed");
    }

    // ── JSON-RPC dispatch ─────────────────────────────────────────────────────

    /**
     * Parses and dispatches a single JSON-RPC message.
     *
     * @param rawMessage the raw JSON-RPC 2.0 message text
     * @return the JSON-encoded response string, or {@code null} for notifications (no {@code id})
     */
    public String handle(String rawMessage) {
        try {
            JsonNode body   = mapper.readTree(rawMessage);
            String   method = body.path("method").asText("");
            JsonNode id     = body.path("id");

            // Notifications have no "id" — no response
            if (id.isMissingNode() || id.isNull()) return null;

            ObjectNode result = switch (method) {
                case "initialize" -> handleInitialize(body);
                case "ping"       -> mapper.createObjectNode();
                case "tools/list" -> tools.getToolInfo();
                case "tools/call" -> handleToolsCall(body);
                default           -> null;
            };

            if (result != null) {
                return mapper.writeValueAsString(envelope(id, result));
            }
            ObjectNode error = mapper.createObjectNode()
                    .put("code", -32601)
                    .put("message", "Method not found: " + method);
            return mapper.writeValueAsString(envelopeError(id, error));

        } catch (Exception e) {
            log.warn("Error handling message: {}", rawMessage, e);
            return null;
        }
    }

    private ObjectNode handleInitialize(JsonNode body) {
        log.info("MCP initialize from '{}'",
                body.path("params").path("clientInfo").path("name").asText("unknown"));
        return tools.buildInitializeResult(body);
    }

    private ObjectNode handleToolsCall(JsonNode body) {
        JsonNode params   = body.path("params");
        String   toolName = params.path("name").asText("");
        JsonNode args     = params.path("arguments");
        String   key      = "stdio:" + UUID.randomUUID();

        ArrayNode content;
        boolean   isError = false;
        try {
            content = tools.dispatchToolCall(toolName, args, key);
        } catch (Exception e) {
            log.error("Tool '{}' failed: {}", toolName, e.getMessage(), e);
            content = mapper.createArrayNode().add(
                    mapper.createObjectNode().put("type", "text")
                            .put("text", "Tool execution failed: " + e.getMessage()));
            isError = true;
        }
        ObjectNode result = mapper.createObjectNode();
        result.set("content", content);
        result.put("isError", isError);
        return result;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private ObjectNode envelope(JsonNode id, ObjectNode result) {
        ObjectNode r = mapper.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id);
        r.set("result", result);
        return r;
    }

    private ObjectNode envelopeError(JsonNode id, ObjectNode error) {
        ObjectNode r = mapper.createObjectNode();
        r.put("jsonrpc", "2.0");
        r.set("id", id);
        r.set("error", error);
        return r;
    }
}
