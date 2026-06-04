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
├── McpController.java      @RestController — JSON-RPC 2.0 protocol handler only
│                           POST /mcp handles: initialize, ping, tools/list, tools/call
│                           GET  /mcp returns 405 (no SSE channel)
├── McpToolProvider.java    Single-abstract-method interface
│                           toolDefinitions() is the only required implementation
│                           findMcpTool / dispatchToolCall / getToolInfo are defaults
└── ToolDefinition.java     Per-tool descriptor: name, description, parameters,
                            hasTool predicate, executeTool executor

src/test/java/com/lantz/mcp/
├── ToolDefinitionTest.java       21 tests — record, factory, hasTool, executeTool, Executor
├── McpToolProviderTest.java      22 tests — routing, dispatch, catalog building, caching
└── McpControllerTest.java        18 tests — MockMvc for all JSON-RPC methods and branches
```

## Architecture

`McpController` depends only on `McpToolProvider`. Swap the provider to change the tool set.

```
McpController (@RestController, @RequestMapping("/mcp"))
      │
      │  McpToolProvider (SAM interface)
      │      toolDefinitions()        ← IMPLEMENT THIS (required)
      │      mcpServerName()          ← override for custom server identity (optional)
      │      mcpServerVersion()       ← override for custom server version  (optional)
      │          │
      │          ├── default findMcpTool(prompt)         → first hasTool() match
      │          ├── default dispatchToolCall(...)        → executeTool() on matched tool
      │          ├── default getToolInfo()               → MCP catalog JSON (cached)
      │          └── default buildInitializeResult(body) → initialize response ObjectNode
      │
      └── ToolDefinition (per-tool)
              name()          → MCP tool identifier
              description()   → LLM-readable description (appears in tools/list)
              parameters()    → List<ToolParameter> → inputSchema
              hasTool(prompt) → Predicate<String>
              executeTool(args, memoryKey) → Executor → ArrayNode (MCP content blocks)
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

`findMcpTool`, `dispatchToolCall`, `getToolInfo`, and `buildInitializeResult` do not need
to be overridden — the default implementations cover all standard behaviour.

`findMcpTool`, `dispatchToolCall`, and `getToolInfo` do not need to be overridden;
the default implementations cover all standard behaviour.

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
| `initialize` | `McpController.handleInitialize` — assigns `Mcp-Session-Id` header |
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
- **`ToolDefinitionTest`** — unit tests for the `ToolDefinition` type and its factory
- **`McpToolProviderTest`** — tests for the interface's default methods using lambda implementations
- **`McpControllerTest`** — MockMvc standalone tests for every JSON-RPC path through `McpController`

## Using in ai-router (or any Spring Boot app)

Add `mavenLocal()` to your repositories and:
```groovy
implementation 'com.lantz:mcpserver:1.2.0'
```

If your app's base package doesn't include `com.lantz.mcp`, explicitly scan it:
```java
@SpringBootApplication
@ComponentScan({"com.yourapp", "com.lantz.mcp"})
public class Application { … }
```

Provide a `McpToolProvider` bean — Spring will wire it into `McpController` automatically.
