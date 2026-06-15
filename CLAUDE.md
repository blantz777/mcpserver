# mcpserver — MCP Server Library

Reusable Spring Boot library implementing the MCP (Model Context Protocol) Streamable HTTP
transport. Provides the `POST /mcp` and `GET /mcp` endpoints with JSON-RPC 2.0 routing.
All tool logic is supplied by the consuming application via `McpToolProvider`.

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (LINE & BRANCH ≥ 0.95)
./gradlew publishToMavenLocal    # install com.lantz:mcpserver:1.6.0 to ~/.m2
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
```

Artifact coordinates: **`com.lantz:mcpserver:1.6.0`**

## Key dependency notes

- **Java 21 toolchain, Java 21 bytecode target** — `languageVersion = 21`, compiled with
  `sourceCompatibility = 21` / `targetCompatibility = 21` so the library is usable by any
  Java 21+ project.
- **`compileOnly` Spring** — `spring-webmvc`, `spring-boot`, `spring-boot-autoconfigure`, the
  Jakarta servlet API, and `slf4j-api` are declared `compileOnly`. They must be present in the
  consuming application's runtime classpath (any Spring Boot web app provides them automatically).
- **`api` Jackson** — `jackson-databind` is part of the public API surface (`ArrayNode`,
  `ObjectNode` appear in `McpToolProvider` and `ToolDefinition` method signatures).
- **`api 'com.lantz:mcpclient:1.0.0'`** — the shared tool POJOs (`ToolDefinition`,
  `ToolParameter`, `ToolExecutor`) are *not* defined in this project; they are provided by the
  mcpclient library and re-exported as `api` so consumers of mcpserver get them transitively.
  Despite living in the mcpclient artifact, those types use the `com.lantz.mcpserver.pojo.*` /
  `com.lantz.mcpserver.*` package namespace (see Source layout).
- No Spring Boot plugin — this is a `java-library`, not an executable JAR.

## Source layout

This project's own source tree contains exactly five classes (the tool POJOs come from the
mcpclient dependency — see "Key dependency notes"):

```
src/main/java/com/lantz/mcpserver/
├── config/
│   ├── McpAutoConfiguration.java   Spring Boot auto-config; registers McpController (web) or
│   │                               StdioMcpServer (non-web) based on classpath / mcp.server.http
│   └── McpToolProvider.java        SAM interface — toolDefinitions() is the only required impl;
│                                   onToolCallProgress / findMcpTool / dispatchToolCall / getToolInfo
│                                   / buildInitializeResult / getPromptInfo / getPrompt /
│                                   buildPromptMessage are defaults
├── controller/
│   └── McpController.java          @RestController — thin HTTP entry point; delegates to McpService
│                                   POST /mcp → McpService (JSON, or SSE for tools/call)
│                                   GET  /mcp → 405 (no SSE channel)
└── service/
    ├── McpService.java             JSON-RPC 2.0 dispatch logic; all MCP protocol handling
    │                               initialize, ping, tools/list, tools/call (+ SSE), prompts/list,
    │                               prompts/get
    └── StdioMcpServer.java         CommandLineRunner — reads JSON-RPC from stdin, writes to stdout

Provided by the mcpclient library (api dependency), under the com.lantz.mcpserver.* namespace:
    com.lantz.mcpserver.pojo.ToolDefinition    Per-tool descriptor: name, description, parameters,
                                               needsNarration, hasTool predicate, executeTool executor
    com.lantz.mcpserver.pojo.ToolParameter     name + description record; maps to one inputSchema property
    com.lantz.mcpserver.ToolExecutor           @FunctionalInterface — execute(JsonNode, String) throws Exception

src/test/java/com/lantz/mcpserver/
├── config/
│   ├── McpAutoConfigurationTest.java   2 nested @SpringBootTest slices: HTTP mode (default) and
│   │                                   stdio mode (mcp.server.http=false)
│   └── McpToolProviderTest.java
├── controller/
│   └── McpControllerTest.java          MockMvc unit tests; McpService mocked
└── service/
    ├── McpServiceTest.java             Direct handleJsonRpc() / SSE tests for all JSON-RPC methods
    └── StdioMcpServerTest.java
```

## Architecture

`McpController` and `StdioMcpServer` both depend only on `McpToolProvider`. Swap the provider to change the tool set; the transport wires itself automatically via `McpAutoConfiguration`.

```
McpAutoConfiguration
  ├── @ConditionalOnProperty(mcp.server.http=true)              → registers McpController   (HTTP transport)
  └── @ConditionalOnProperty(mcp.server.http=false/absent)     → registers StdioMcpServer  (stdio transport)

McpController (@RestController, @RequestMapping("/mcp"))   [com.lantz.mcpserver.controller]
      │  delegates all logic to
McpService                                                 [com.lantz.mcpserver.service]
StdioMcpServer (CommandLineRunner)                         [com.lantz.mcpserver.service]
      │
      │  McpToolProvider (SAM interface)                   [com.lantz.mcpserver.config]
      │      toolDefinitions()        ← IMPLEMENT THIS (required)
      │      mcpServerName()          ← override for custom server identity (optional)
      │      mcpServerVersion()       ← override for custom server version  (optional)
      │          │
      │          ├── default onToolCallProgress(sink)      → bind/clear SSE progress sink (no-op)
      │          ├── default findMcpTool(prompt)          → first hasTool() match
      │          ├── default dispatchToolCall(...)         → executeTool() on matched tool
      │          ├── default getToolInfo()                → MCP catalog JSON (cached)
      │          ├── default buildInitializeResult(body)  → initialize response ObjectNode
      │          ├── default getPromptInfo()              → prompts/list response ObjectNode
      │          ├── default getPrompt(name, args)        → prompts/get response ObjectNode
      │          └── default buildPromptMessage(tool, args) → slash-command message text
      │
      └── ToolDefinition (per-tool, from mcpclient)        [com.lantz.mcpserver.pojo]
              name()          → MCP tool identifier
              description()   → LLM-readable description (appears in tools/list)
              parameters()    → List<ToolParameter> → inputSchema [com.lantz.mcpserver.pojo]
              needsNarration()→ whether the result should be LLM-narrated (default false)
              hasTool(prompt) → Predicate<String>
              executeTool(args, memoryKey) → ToolExecutor → ArrayNode  [com.lantz.mcpserver]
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

All default methods — `onToolCallProgress`, `findMcpTool`, `dispatchToolCall`, `getToolInfo`,
`buildInitializeResult`, `getPromptInfo`, `getPrompt`, and `buildPromptMessage` — do not need to
be overridden; the default implementations cover all standard behaviour. (`onToolCallProgress` is
a no-op by default; override it to stream `notifications/progress` events during SSE `tools/call`.)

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
| `tools/call` | `McpToolProvider.dispatchToolCall()` — streams over SSE (with keepalives + `notifications/progress`) when the client sends `Accept: text/event-stream`, otherwise plain JSON |
| `prompts/list` | `McpToolProvider.getPromptInfo()` |
| `prompts/get` | `McpToolProvider.getPrompt()` — JSON-RPC error `-32602` for an unknown prompt name |
| Unknown method | JSON-RPC error `-32601` |
| `GET /mcp` | 405 — signals no SSE subsidiary channel |

> The stdio transport (`StdioMcpServer`) handles only `initialize`, `ping`, `tools/list`, and
> `tools/call`; `prompts/*` and SSE streaming are HTTP-only.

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
./gradlew test                   # runs the test suite
./gradlew jacocoTestCoverageVerification  # enforces LINE ≥ 0.95 AND BRANCH ≥ 0.95
```

Coverage gate: **LINE ≥ 0.95 AND BRANCH ≥ 0.95** (`jacocoTestCoverageVerification`, wired into
`check`). Current actuals are ~0.974 line / ~0.985 branch.

Tests use:
- **`config/McpAutoConfigurationTest`** — two nested `@SpringBootTest` slices: HTTP mode (the
  default when spring-webmvc is present and `mcp.server.http` is not `false`) and stdio mode
  (`mcp.server.http=false`)
- **`config/McpToolProviderTest`** — tests for the interface's default methods using lambda implementations
- **`controller/McpControllerTest`** — MockMvc standalone unit tests; `McpService` is mocked
- **`service/McpServiceTest`** — direct `handleJsonRpc()` / SSE calls covering all JSON-RPC protocol paths
- **`service/StdioMcpServerTest`** — stdin/stdout simulation for the stdio transport runner

## Using in ai-router (or any Spring Boot app)

Add `mavenLocal()` to your repositories and:
```groovy
implementation 'com.lantz:mcpserver:1.6.0'
```

Set the transport in `application.properties`:
```properties
# HTTP transport
mcp.server.http=true

# Stdio transport (default — omit or set to false)
# mcp.server.http=false
```

If your app's base package doesn't include `com.lantz.mcpserver`, explicitly scan it:
```java
@SpringBootApplication
@ComponentScan({"com.yourapp", "com.lantz.mcpserver"})
public class Application { … }
```

`com.lantz.mcpserver` covers all subpackages (`config`, `controller`, `service`) so a single
scan entry is sufficient. Note that auto-configuration (`McpAutoConfiguration`) is registered via
`META-INF/spring/...AutoConfiguration.imports`, so for a standard `@SpringBootApplication` the
transport beans are wired automatically once a `McpToolProvider` bean is present.

Provide a `McpToolProvider` bean — `McpAutoConfiguration` wires it into the correct transport
automatically.
