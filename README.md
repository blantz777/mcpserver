# McpServer Framework

Add MCP (Model Context Protocol) tool support to any Spring Boot application in minutes —
without writing protocol code, managing JSON-RPC envelopes, or understanding transport details.

The **McpServer Framework** is a lightweight Java library that turns your Spring Boot app into
a fully compliant MCP server. Define your tools, drop in the dependency, and your application
immediately speaks the protocol that AI assistants like Claude Code use to invoke external
capabilities. Both transport modes are supported out of the box:

- **HTTP** — serves `POST /mcp` for network-accessible tool servers; ideal for shared or
  remote deployments where multiple clients connect to one running instance
- **Stdio** — launches as a subprocess managed by the MCP client; ideal for local tools that
  run on demand and require no always-on server

Transport selection is controlled by a single property: set `mcp.server.http=true` for HTTP
mode, or omit it (the default) for stdio mode.

The entire protocol surface — `initialize` handshake, `tools/list` catalog, `tools/call`
dispatch, `prompts/list` slash commands, session ID management, and graceful error responses —
is handled by the framework. Your code defines *what* the tools do; the framework handles *how*
they are advertised and invoked.

**Light footprint.** Spring (`spring-webmvc`, `spring-boot`) and SLF4J are `compileOnly` —
provided by your app at runtime. The library itself brings two `api` dependencies transitively:
`jackson-databind` and `com.lantz:mcpclient` (the latter supplies the shared `ToolDefinition` /
`ToolParameter` / `ToolExecutor` types).

---

## Installation

Published to local Maven. Add to your project:

**`build.gradle`**
```groovy
repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation 'com.lantz:mcpserver:1.6.0'
}
```

**`pom.xml`**
```xml
<dependency>
    <groupId>com.lantz</groupId>
    <artifactId>mcpserver</artifactId>
    <version>1.6.0</version>
</dependency>
```

---

## Quick start

### 1. Implement `McpToolProvider`

`McpToolProvider` is a **single-abstract-method interface** — implement only `toolDefinitions()`.
All routing, dispatch, and catalog-building are provided as `default` methods.

```java
@Component
public class MyTools implements McpToolProvider {

    @Override
    public List<ToolDefinition> toolDefinitions() {
        return List.of(
            ToolDefinition.of(
                "greet",
                "Returns a personalised greeting. Use when the user asks to be greeted.",
                List.of(new ToolParameter("name", "The name to greet.")),
                prompt -> prompt.toLowerCase().contains("greet"),
                (args, memoryKey) -> {
                    String name = args.path("name").asText("World");
                    JsonNodeFactory f = JsonNodeFactory.instance;
                    return f.arrayNode().add(
                        f.objectNode().put("type", "text").put("text", "Hello, " + name + "!"));
                }
            )
        );
    }
}
```

### 2. Select a transport

Set `mcp.server.http` in your `application.properties`:

```properties
# HTTP transport — serves POST /mcp over the network
mcp.server.http=true

# Stdio transport (default when property is absent or false)
# mcp.server.http=false
```

`McpAutoConfiguration` reads this property and registers the correct bean automatically — no
explicit `@Bean` registration needed. If your app's base package doesn't cover
`com.lantz.mcpserver`, add a scan entry:

```java
@SpringBootApplication
@ComponentScan({"com.example.myapp", "com.lantz.mcpserver"})
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

`com.lantz.mcpserver` covers all subpackages (`config`, `controller`, `service`) so one entry
is sufficient.

### 3. Configure Claude Code (or any MCP client)

Add to `~/.claude/settings.json`:
```json
{
  "mcpServers": {
    "my-server": {
      "url": "http://localhost:8080/mcp",
      "timeout": 60000
    }
  }
}
```

---

## Core concepts

### `ToolDefinition` — `com.lantz.mcpserver.pojo` (provided by the mcpclient dependency)

Each tool is fully self-contained in a `ToolDefinition`:

| Method | Purpose |
|--------|---------|
| `name()` | MCP tool identifier (e.g. `"generate_image"`) |
| `description()` | LLM-readable description of *when* to call the tool |
| `parameters()` | Ordered list of `ToolParameter(name, description)` for the MCP `inputSchema` |
| `needsNarration()` | `true` if the result should be narrated by an LLM; `false` to return verbatim |
| `hasTool(String prompt)` | Returns `true` if the prompt warrants calling this tool |
| `executeTool(JsonNode args, String memoryKey)` | Executes the tool; returns MCP content blocks |

Use the static factory to avoid boilerplate:

```java
ToolDefinition.of(
    "tool_name",           // name
    "When to use this...", // description (shown to the LLM in tools/list)
    List.of(               // parameters → inputSchema
        new ToolParameter("param1", "What param1 means")
    ),
    prompt -> prompt.contains("keyword"),   // hasTool predicate
    (args, memoryKey) -> {                  // Executor lambda
        String value = args.path("param1").asText();
        // ... do work ...
        return buildTextContent("Result: " + value);
    }
    // optional 6th arg: needsNarration (boolean, default false)
    // pass true if the result is structured data that should be narrated by an LLM
)
```

### `McpToolProvider` — `com.lantz.mcpserver.config`

Implement only `toolDefinitions()`. The interface provides everything else:

```
toolDefinitions()              ← implement this (required)
mcpServerName()                ← override for a custom server identity (optional, default: "mcp-server")
mcpServerVersion()             ← override for a custom server version  (optional, default: "1.0.0")
    │
    ├── onToolCallProgress(sink)   no-op by default; override to stream notifications/progress over SSE
    ├── findMcpTool(prompt)        iterates list, returns first matching tool name (or null)
    ├── dispatchToolCall(...)      finds by name (case-insensitive), calls executeTool()
    ├── getToolInfo()              builds MCP tools/list catalog JSON; cached per class
    ├── buildInitializeResult(body) builds the initialize response ObjectNode;
    │                               called by both McpController and StdioMcpServer
    ├── getPromptInfo()            builds the prompts/list response (one prompt per tool)
    ├── getPrompt(name, args)      builds the prompts/get response
    └── buildPromptMessage(tool, args) produces the slash-command message text
```

`mcpServerName()` and `mcpServerVersion()` appear in the MCP `initialize` response under
`serverInfo`. Override them to give the handshake a meaningful identity:

```java
@Override public String mcpServerName()    { return "my-weather-service"; }
@Override public String mcpServerVersion() { return "2.1.0"; }
```

### `McpController` — `com.lantz.mcpserver.controller`

A thin `@RestController @RequestMapping("/mcp")` with two responsibilities: accepting
`POST /mcp` and returning 405 for `GET /mcp`. All JSON-RPC logic is in `McpService`.

### `McpService` — `com.lantz.mcpserver.service`

Handles all MCP JSON-RPC dispatch:

| Request | Behaviour |
|---------|-----------|
| `POST /mcp` — `initialize` | Handshake; assigns `Mcp-Session-Id` header |
| `POST /mcp` — `notifications/*` (no `id`) | 202 No Content |
| `POST /mcp` — `ping` | Empty result |
| `POST /mcp` — `tools/list` | Delegates to `McpToolProvider.getToolInfo()` |
| `POST /mcp` — `tools/call` | Delegates to `McpToolProvider.dispatchToolCall()` |
| `POST /mcp` — `prompts/list` | Delegates to `McpToolProvider.getPromptInfo()` — enables slash commands in Claude Code |
| `POST /mcp` — `prompts/get` | Delegates to `McpToolProvider.getPrompt()` |
| `POST /mcp` — unknown method | JSON-RPC error `-32601` |
| `GET /mcp` | 405 Method Not Allowed (no SSE channel) |

---

## Content blocks

`executeTool` must return an `ArrayNode` of MCP content blocks.

**Text block:**
```java
JsonNodeFactory f = JsonNodeFactory.instance;
return f.arrayNode().add(
    f.objectNode().put("type", "text").put("text", "Your result here")
);
```

**Image block (inline PNG):**
```java
String base64 = Base64.getEncoder().encodeToString(imageBytes);
return f.arrayNode()
    .add(f.objectNode().put("type", "text").put("text", "Image generated"))
    .add(f.objectNode().put("type", "image").put("data", base64).put("mimeType", "image/png"));
```

---

## Complete example — multiple tools

```java
@Component
public class WeatherTools implements McpToolProvider {

    private final WeatherService weather;
    private final MapService maps;

    public WeatherTools(WeatherService weather, MapService maps) {
        this.weather = weather;
        this.maps = maps;
    }

    @Override
    public List<ToolDefinition> toolDefinitions() {
        return List.of(currentWeather(), forecastTool(), mapTool());
    }

    private ToolDefinition currentWeather() {
        return ToolDefinition.of(
            "get_current_weather",
            "Use this tool to get the current weather for a city or location. " +
            "Call it when the user asks about the weather right now.",
            List.of(
                new ToolParameter("location", "City name or coordinates."),
                new ToolParameter("units",    "Temperature units: celsius or fahrenheit.")
            ),
            prompt -> {
                String lower = prompt.toLowerCase();
                return lower.contains("weather") || lower.contains("temperature");
            },
            (args, key) -> {
                String loc   = args.path("location").asText("unknown");
                String units = args.path("units").asText("celsius");
                WeatherData data = weather.getCurrent(loc, units);
                JsonNodeFactory f = JsonNodeFactory.instance;
                return f.arrayNode().add(
                    f.objectNode().put("type", "text")
                        .put("text", data.summary()));
            }
        );
    }

    private ToolDefinition forecastTool() {
        return ToolDefinition.of(
            "get_weather_forecast",
            "Use this when the user asks about future weather — tomorrow, this week, next weekend, etc.",
            List.of(
                new ToolParameter("location", "City name."),
                new ToolParameter("days",     "Number of days ahead (1–7).")
            ),
            prompt -> prompt.toLowerCase().contains("forecast")
                   || prompt.toLowerCase().contains("tomorrow"),
            (args, key) -> {
                String loc = args.path("location").asText();
                int days   = args.path("days").asInt(3);
                return buildText(weather.getForecast(loc, days).summary());
            }
        );
    }

    private ToolDefinition mapTool() {
        return ToolDefinition.of(
            "get_map",
            "Returns a map image for a location. Use when the user asks to see a map.",
            List.of(new ToolParameter("location", "Place to show on the map.")),
            prompt -> prompt.toLowerCase().contains("map"),
            (args, key) -> {
                byte[] png = maps.getPng(args.path("location").asText());
                String b64 = java.util.Base64.getEncoder().encodeToString(png);
                JsonNodeFactory f = JsonNodeFactory.instance;
                return f.arrayNode()
                    .add(f.objectNode().put("type", "text").put("text", "Map generated"))
                    .add(f.objectNode().put("type","image").put("data",b64).put("mimeType","image/png"));
            }
        );
    }

    private static ArrayNode buildText(String text) {
        JsonNodeFactory f = JsonNodeFactory.instance;
        return f.arrayNode().add(f.objectNode().put("type", "text").put("text", text));
    }
}
```

---

## Tool catalog (tools/list response)

`McpToolProvider.getToolInfo()` builds this automatically from the `ToolDefinition` list:

```json
{
  "tools": [
    {
      "name": "get_current_weather",
      "description": "Use this tool to get the current weather...",
      "inputSchema": {
        "type": "object",
        "properties": {
          "location": { "type": "string", "description": "City name or coordinates." },
          "units":    { "type": "string", "description": "Temperature units: celsius or fahrenheit." }
        },
        "required": ["location", "units"]
      }
    }
  ]
}
```

The catalog is cached per `McpToolProvider` implementation class. Clear
`McpToolProvider.TOOL_CATALOG_CACHE` to force a rebuild (e.g. after hot-reload in development).

---

## Transport details (MCP 2024-11-05)

The server implements the **Streamable HTTP** transport from the MCP spec version `2024-11-05`:

- All client messages are `POST /mcp` with `Content-Type: application/json`
- Most methods get a synchronous JSON response. For `tools/call`, when the client sends
  `Accept: text/event-stream` the response is an SSE stream on that same POST — periodic
  keepalive comments hold the connection open while the tool runs, optional
  `notifications/progress` events report progress, and a final `data:` event carries the
  JSON-RPC result
- `GET /mcp → 405` signals there is no persistent SSE *subsidiary* channel (the SSE for a tool
  call rides on the POST itself)
- Each `initialize` response includes a `Mcp-Session-Id` header; pass it back on subsequent requests to enable session-scoped memory in `dispatchToolCall`'s `memoryKey` parameter

---

## Building from source

```bash
./gradlew build                  # compile + test + coverage check (LINE & BRANCH ≥ 0.95)
./gradlew publishToMavenLocal    # install to ~/.m2/repository
./gradlew jacocoTestReport       # HTML coverage report → build/reports/jacoco/
```

---

## Exploring the codebase

This project has an [Understand Anything](https://github.com/Egonex-AI/Understand-Anything)
knowledge graph checked into `.ua/`, mapping its architecture, layers, and a guided tour of the
source. To browse it, run:

```bash
npx https://github.com/Egonex-AI/Understand-Anything/releases/latest/download/understand-anything-viewer.tgz /path/to/mcpserver
```

This starts a local dashboard server and prints a one-time tokenized URL to open in your
browser (the token is generated fresh per run, so there's no fixed link to bookmark here).
