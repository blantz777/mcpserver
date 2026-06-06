# mcpserver — MCP Server Library

Reusable Spring Boot library implementing the MCP (Model Context Protocol) Streamable HTTP
transport. Provides the `POST /mcp` and `GET /mcp` endpoints with JSON-RPC 2.0 routing.
All tool logic is supplied by the consuming application via `McpToolProvider`.

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (≥ 95%)
./gradlew publishToMavenLocal    # install com.lantz:mcpserver:1.2.0 to ~/.m2
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
```

Artifact coordinates: **`com.lantz:mcpserver:1.2.0`**

## Key dependency notes

- **Java 25 toolchain, Java 21 bytecode target** — compiled with `sourceCompatibility = 21`
  so the library is usable by any Java 21+ project.
- **`compileOnly` Spring** — `spring-webmvc` and `slf4j-api` are declared `compileOnly`.
  They must be present in the consuming application's runtime classpath (any Spring Boot app
  provides them automatically).
- **`api` Jackson** — `jackson-databind` is part of the public API surface (`ArrayNode`,
  `ObjectNode` appear in `McpToolProvider` and `ToolDefinition` method signatures).
- No Spring Boot plugin — this is a `java-library`, not an executable JAR.

## Source layout

```
src/main/java/com/lantz/mcp/
├── config/
│   ├── McpAutoConfiguration.java   Spring Boot auto-config; registers McpController (web) or
│   │                               StdioMcpServer (non-web) based on classpath
│   └── McpToolProvider.java        SAM interface — toolDefinitions() is the only required impl;
│                                   findMcpTool / dispatchToolCall / getToolInfo / buildInitializeResult
│                                   / getPromptInfo / getPrompt / buildPromptMessage are defaults
├── controller/
│   └── McpController.java          @RestController — thin HTTP entry point; delegates to McpService
│                                   POST /mcp → McpService.handleJsonRpc()
│                                   GET  /mcp → 405 (no SSE channel)
├── pojo/
│   ├── ToolDefinition.java         Per-tool descriptor: name, description, parameters,
│   │                               hasTool predicate, executeTool executor
│   └── ToolParameter.java          name + description record; maps to one inputSchema property
└── service/
    ├── McpService.java             JSON-RPC 2.0 dispatch logic; all MCP protocol handling
    │                               initialize, ping, tools/list, tools/call, prompts/list, prompts/get
    ├── StdioMcpServer.java         CommandLineRunner — reads JSON-RPC from stdin, writes to stdout
    └── ToolExecutor.java           @FunctionalInterface — execute(JsonNode, String) throws Exception

src/test/java/com/lantz/mcpserver/
├── ToolDefinitionTest.java
├── config/
│   ├── McpAutoConfigurationTest.java   3 nested @SpringBootTest slices (HTTP / stdio / default)
│   └── McpToolProviderTest.java
├── controller/
│   └── McpControllerTest.java          MockMvc unit tests; McpService mocked
└── service/
    ├── McpServiceTest.java             Direct handleJsonRpc() tests for all JSON-RPC methods
    └── StdioMcpServerTest.java
```

## Architecture

`McpController` and `StdioMcpServer` both depend only on `McpToolProvider`. Swap the provider to change the tool set; the transport wires itself automatically via `McpAutoConfiguration`.

```
McpAutoConfiguration
  ├── @ConditionalOnProperty(mcp.server.http=true)              → registers McpController   (HTTP transport)
  └── @ConditionalOnProperty(mcp.server.http=false/absent)     → registers StdioMcpServer  (stdio transport)

McpController (@RestController, @RequestMapping("/mcp"))   [com.lantz.mcp.controller]
      │  delegates all logic to
McpService                                                 [com.lantz.mcp.service]
StdioMcpServer (CommandLineRunner)                         [com.lantz.mcp.service]
      │
      │  McpToolProvider (SAM interface)                   [com.lantz.mcp.config]
      │      toolDefinitions()        ← IMPLEMENT THIS (required)
      │      mcpServerName()          ← override for custom server identity (optional)
      │      mcpServerVersion()       ← override for custom server version  (optional)
      │          │
      │          ├── default findMcpTool(prompt)          → first hasTool() match
      │          ├── default dispatchToolCall(...)         → executeTool() on matched tool
      │          ├── default getToolInfo()                → MCP catalog JSON (cached)
      │          ├── default buildInitializeResult(body)  → initialize response ObjectNode
      │          ├── default getPromptInfo()              → prompts/list response ObjectNode
      │          ├── default getPrompt(name, args)        → prompts/get response ObjectNode
      │          └── default buildPromptMessage(tool, args) → slash-command message text
      │
      └── ToolDefinition (per-tool)                       [com.lantz.mcp.pojo]
              name()          → MCP tool identifier
              description()   → LLM-readable description (appears in tools/list)
              parameters()    → List<ToolParameter> → inputSchema [com.lantz.mcp.pojo]
              hasTool(prompt) → Predicate<String>
              executeTool(args, memoryKey) → ToolExecutor → ArrayNode  [com.lantz.mcp.service]
```

## Implementing McpToolProvider

```java
@Component
public class MyTools implements McpToolProvider {

    @Override
    public List<ToolDefinition> toolDefinitions() {
        return List.of(
            ToolDefinition.of(
                "tool_name",
                "LLM-facing description of when to call this tool.",
                List.of(
                    new ToolParameter("param",  "What the parameter means.")
                ),
                prompt -> prompt.toLowerCase().contains("keyword"),   // hasTool
                (args, memoryKey) -> {                                 // executeTool
                    String input = args.path("param").asText();
                    // … do work …
                    JsonNodeFactory f = JsonNodeFactory.instance;
                    return f.arrayNode().add(
                        f.objectNode().put("type", "text").put("text", "Result: " + input));
                }
            )
        );
    }

    // Optional — advertise a meaningful identity in the MCP initialize handshake.
    // Defaults to "mcp-server" / "1.0.0" if not overridden.
    @Override public String mcpServerName()    { return "my-service"; }
    @Override public String mcpServerVersion() { return "1.0.0"; }
}
```

All default methods — `findMcpTool`, `dispatchToolCall`, `getToolInfo`, `buildInitializeResult`,
`getPromptInfo`, `getPrompt`, and `buildPromptMessage` — do not need to be overridden; the
default implementations cover all standard behaviour.

## Content block formats

**Text:**
```java
JsonNodeFactory f = JsonNodeFactory.instance;
return f.arrayNode().add(
    f.objectNode().put("type", "text").put("text", "your result"));
```

**Inline image (PNG):**
```java
String b64 = Base64.getEncoder().encodeToString(pngBytes);
return f.arrayNode()
    .add(f.objectNode().put("type", "text").put("text", "Image URL: http://…"))
    .add(f.objectNode().put("type", "image").put("data", b64).put("mimeType", "image/png"));
```

## MCP protocol (2024-11-05 Streamable HTTP)

| JSON-RPC method | Handled by |
|---|---|
| `initialize` | `McpService.handleInitialize` — assigns `Mcp-Session-Id` header |
| `notifications/*` (no `id`) | 202 No Content — no-op |
| `ping` | Empty result object |
| `tools/list` | `McpToolProvider.getToolInfo()` |
| `tools/call` | `McpToolProvider.dispatchToolCall()` |
| Unknown method | JSON-RPC error `-32601` |
| `GET /mcp` | 405 — signals no SSE subsidiary channel |

`Mcp-Session-Id` from `initialize` is passed as `memoryKey` prefix to `dispatchToolCall`,
allowing implementations to maintain per-session state across tool calls.

## Tool catalog caching

`McpToolProvider.TOOL_CATALOG_CACHE` is a static `ConcurrentHashMap<Class<?>, ObjectNode>`.
The catalog is built once per `McpToolProvider` implementation class and reused on every
subsequent `tools/list` request. Clear it explicitly if tool definitions change at runtime:

```java
McpToolProvider.TOOL_CATALOG_CACHE.clear();
```

## Testing

```bash
./gradlew test                   # runs all 61 tests
./gradlew jacocoTestCoverageVerification  # enforces ≥ 95% instruction coverage
```

Coverage target: **95% instruction coverage** (currently 100% instruction / 100% branch).

Tests use:
- **`config/McpAutoConfigurationTest`** — three `@SpringBootTest` slices: HTTP mode (`mcp.server.http=true`), stdio mode (`mcp.server.http=false`), and stdio as default (property absent)
- **`config/McpToolProviderTest`** — tests for the interface's default methods using lambda implementations
- **`controller/McpControllerTest`** — MockMvc standalone unit tests; `McpService` is mocked
- **`service/McpServiceTest`** — direct `handleJsonRpc()` calls covering all JSON-RPC protocol paths
- **`service/StdioMcpServerTest`** — stdin/stdout simulation for the stdio transport runner
- **`ToolDefinitionTest`** — unit tests for the `ToolDefinition` type and its factory

## Using in ai-router (or any Spring Boot app)

Add `mavenLocal()` to your repositories and:
```groovy
implementation 'com.lantz:mcpserver:1.2.0'
```

Set the transport in `application.properties`:
```properties
# HTTP transport
mcp.server.http=true

# Stdio transport (default — omit or set to false)
# mcp.server.http=false
```

If your app's base package doesn't include `com.lantz.mcp`, explicitly scan it:
```java
@SpringBootApplication
@ComponentScan({"com.yourapp", "com.lantz.mcp"})
public class Application { … }
```

`com.lantz.mcp` covers all subpackages (`config`, `controller`, `pojo`, `service`) so a single
scan entry is sufficient.

Provide a `McpToolProvider` bean — `McpAutoConfiguration` wires it into the correct transport
automatically.
