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

Transport selection: a servlet web application with Spring MVC gets HTTP mode by default
(`mcp.server.http=true` or absent); an application without Spring MVC, or one that sets
`mcp.server.http=false`, gets stdio mode.

The protocol itself (JSON-RPC, lifecycle, version negotiation, sessions) is implemented by the
official MCP Java SDK (`io.modelcontextprotocol.sdk:mcp-core` 2.1.0); this library adapts your
`McpToolProvider` to it.

The entire protocol surface — `initialize` handshake, `tools/list` catalog, `tools/call`
dispatch, `prompts/list` slash commands, session ID management, and graceful error responses —
is handled by the framework. Your code defines *what* the tools do; the framework handles *how*
they are advertised and invoked.

**Light footprint.** Spring (`spring-webmvc`, `spring-boot`) and SLF4J are `compileOnly` —
provided by your app at runtime. The library itself brings two `api` dependencies transitively:
`jackson-databind` and `net.blantz:mcp-api` (the framework-free tool model: `ToolDefinition` /
`ToolParameter` / `ToolExecutor` / `ToolErrors`).

---

## Installation

Published as a snapshot to the `ai` organization's Maven registry on Forgejo (CI publishes it after
a passing push to master). Reading it needs a Forgejo token with package scope, set as
`forgejoMavenUser` and `forgejoMavenToken` in `~/.gradle/gradle.properties`; without access, build
it from source. Builds inside the `~/git/ai/cluster-build` composite get it from source instead.
Add to your project:

**`build.gradle`**
```groovy
repositories {
    maven {
        // the ai organization's Maven registry on Forgejo (private: reading needs a token too)
        url = 'http://synology.blantz.net:3000/api/packages/ai/maven'
        allowInsecureProtocol = true
        credentials {
            username = providers.gradleProperty('forgejoMavenUser').orNull
            password = providers.gradleProperty('forgejoMavenToken').orNull
        }
        content { includeGroup 'net.blantz' }
    }
    mavenCentral()
}

dependencies {
    implementation 'net.blantz:mcpserver:2.1.1-SNAPSHOT'
}
```

**`pom.xml`**
```xml
<dependency>
    <groupId>net.blantz</groupId>
    <artifactId>mcpserver</artifactId>
    <version>2.1.1-SNAPSHOT</version>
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
# HTTP transport — serves POST /mcp over the network (default in a Spring MVC web app)
mcp.server.http=true

# Stdio transport (default without Spring MVC; set false to force it in a web app)
# mcp.server.http=false
```

`McpAutoConfiguration` reads this property and registers the correct bean automatically — no
explicit `@Bean` registration needed. If your app's base package doesn't cover
`net.blantz.mcpserver`, add a scan entry:

```java
@SpringBootApplication
@ComponentScan({"com.example.myapp", "net.blantz.mcpserver"})
public class MyApplication {
    public static void main(String[] args) {
        SpringApplication.run(MyApplication.class, args);
    }
}
```

`net.blantz.mcpserver` covers all subpackages (`config`, `controller`, `service`) so one entry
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

### `ToolDefinition` — `net.blantz.mcp.api` (provided by the mcp-api dependency)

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
    // optional 6th arg: source (String) — the MCP server or system that owns the tool
    // pass true if the result is structured data that should be narrated by an LLM
)
```

### `McpToolProvider` — `net.blantz.mcpserver.config`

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

### `McpController` / `McpService` — `net.blantz.mcpserver.controller` / `.service`

Since 2.1.0 the protocol is implemented by the official
[MCP Java SDK](https://github.com/modelcontextprotocol/java-sdk) (`io.modelcontextprotocol.sdk:mcp-core`
2.1.0 + `mcp-json-jackson2`). `McpController` maps `POST`/`DELETE /mcp` to `McpService`, which hands
the raw request to the SDK's servlet Streamable HTTP transport; `GET /mcp` returns 405.
`StdioMcpServer` runs the same SDK server over stdin/stdout. Your `McpToolProvider` supplies the
tools (`getToolInfo()`), prompts (`getPromptInfo()` / `getPrompt()`), tool execution
(`dispatchToolCall()`) and server identity (`buildInitializeResult()`'s `serverInfo` and optional
`instructions`).

| Request | Behaviour |
|---------|-----------|
| `initialize` | Protocol version negotiated by the SDK; HTTP assigns `Mcp-Session-Id` |
| `notifications/*` | 202 |
| `ping`, `logging/setLevel` | Handled by the SDK |
| `tools/list`, `tools/call` | From `getToolInfo()` / `dispatchToolCall()`; a thrown exception or a `ToolErrors` block → `isError: true` |
| Tool annotations | A tool whose `ToolDefinition.effect()` is stated is listed with `annotations`: `READS` → `readOnlyHint: true`; `WRITES` → `readOnlyHint: false`, `destructiveHint: false`; `DESTROYS` → `readOnlyHint: false`, `destructiveHint: true`. `UNSTATED` (the default) lists none |
| `prompts/list`, `prompts/get` | From `getPromptInfo()` / `getPrompt()` (both transports); unknown prompt → `-32602` |
| unknown method | JSON-RPC error `-32601` |
| `DELETE /mcp` | Ends the session |
| `GET /mcp` | 405 (no server-initiated SSE stream) |

Advertised capabilities: `tools`, `prompts`, and `logging` (implemented by the SDK) — nothing else.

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

## Transport details

**Streamable HTTP** (`mcp.server.http=true`, servlet web apps):

- Protocol versions 2025-03-26, 2025-06-18 and 2025-11-25 (the latest is answered to a client that
  asks for anything else). 2024-11-05 did not define Streamable HTTP and is not offered over HTTP.
- `POST /mcp` with `Content-Type: application/json` (else 415) and an `Accept` listing both
  `application/json` and `text/event-stream` (else 400).
- Sessions: every request after `initialize` must carry the `Mcp-Session-Id` it returned — missing
  → 400, unknown/expired/deleted → 404 (clients re-initialize). Idle sessions are evicted after
  12–24 h. Opt-in `mcp.server.session-recovery=true` (default `false`, spec-compliant): a POST with
  an *unknown* session id (e.g. issued before a restart — the TypeScript SDK client does not
  re-initialize on 404) is served on a session the server creates for it via an internal
  `initialize` (latest protocol version, empty client capabilities); one WARN per recovered
  session. A missing header is still 400.
- Transport errors (400/403/404/413/415/5xx) always have a small JSON-RPC body, never a stack
  trace: `{"jsonrpc":"2.0","error":{"code":-32001,"message":"Session not found"},"id":null}`
  (codes: -32700 parse error, -32600 bad request/415/413, -32000 forbidden Origin / shutting down,
  -32001 unknown session, -32603 internal). The session id is the `memoryKey` passed to `dispatchToolCall` (`mcp:<session-id>`).
- Every request is answered on an SSE stream. The stream opens with `: stream-start` and carries a
  `: keepalive` comment every 15 s while a tool runs; `notifications/progress` events are sent
  (via `onToolCallProgress`) only when the client supplied a `progressToken`.
- **Origin validation** (DNS-rebinding protection): requests without `Origin`, or from a loopback
  origin (`localhost`, `127.0.0.1`, `[::1]`, any port, http/https) are accepted; others must be
  listed in `mcp.server.allowed-origins` (comma-separated, `http://host:*` wildcard port, `*` =
  allow all) or get 403.

**stdio** (`mcp.server.http=false`, or no Spring MVC): newline-delimited JSON-RPC; versions
2024-11-05 through 2025-11-25; messages handled one at a time in order; a malformed line gets a
`-32700` parse error and is skipped; the runner returns when stdin closes. `memoryKey` is
`stdio:<session-id>`.

---

## Building from source

```bash
./gradlew build                  # compile + test + coverage check (LINE & BRANCH ≥ 0.95)
./gradlew publishAllPublicationsToForgejoRepository   # publish the snapshot (CI does this on master)
./gradlew jacocoTestReport       # HTML coverage report → build/reports/jacoco/
```

In the cluster workspace use the composite build instead: `cd ~/git/ai/cluster-build &&
./check-all.sh mcpserver` checks this library and every build that depends on it.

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

## Licence

This library is licensed under the GNU Lesser General Public License, version 3 or later (LGPL-3.0-or-later). See [COPYING.LESSER](COPYING.LESSER), which adds to the GNU General Public License in [COPYING](COPYING).
