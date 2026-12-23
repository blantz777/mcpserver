# mcpserver — MCP Server Library

Reusable Spring Boot library exposing an application's tools as an MCP (Model Context Protocol)
server over Streamable HTTP (`/mcp`) or stdio. Since 2.1.0 the protocol (JSON-RPC, lifecycle,
version negotiation, sessions) is implemented by the official MCP Java SDK
(`io.modelcontextprotocol.sdk:mcp-core` + `mcp-json-jackson2` 2.1.0, Jackson 2, servlet transport —
no Spring AI, no WebFlux); this library adapts `McpToolProvider` to it. All tool logic is supplied
by the consuming application via `McpToolProvider`.

## Build & publish

```bash
./gradlew build                  # compile, test, Jacoco coverage check (LINE & BRANCH ≥ 0.95)
./gradlew jacocoTestReport       # HTML coverage → build/reports/jacoco/test/html/
./gradlew publishAllPublicationsToForgejoRepository   # publish the snapshot by hand (CI does it on master)
```

Inside the cluster, build through the composite build: `cd ~/git/ai/cluster-build && ./check-all.sh
mcpserver` checks this library plus every build that depends on it (frontend-protocols, mcpsample,
git-agent, Ai-router) against its source — no publish round trip.

Artifact coordinates: **`net.blantz:mcpserver:2.1.2`** on Maven Central (the newest release; master is the next
`-SNAPSHOT`, published to the Forgejo registry)

## Key dependency notes

- **Java 17 bytecode target** — `compileJava` has `options.release = 17`, so the published
  classes run on Java 17 and newer and main code may use only Java 17's language and API (no
  `List.getFirst()`, no pattern `switch`). The build and the tests are on Java 27.
- **`compileOnly` Spring** — `spring-webmvc`, `spring-boot`, `spring-boot-autoconfigure`, the
  Jakarta servlet API, and `slf4j-api` are declared `compileOnly`. They must be present in the
  consuming application's runtime classpath (any Spring Boot web app provides them automatically).
  Compiled against Spring Boot 4.2.0 / Spring Framework 7.1.0 and servlet-api 6.1.0 (Tomcat 11).
  Every consumer (Ai-router, git-agent, mcpsample) is on Boot 4, so Servlet 6.1 API is fine (e.g.
  `setCharacterEncoding(StandardCharsets.UTF_8)`); a consumer back on Boot 3.5 / Tomcat 10.1 would
  fail on it at runtime.
- **`api` Jackson** — `jackson-databind` is part of the public API surface (`ArrayNode`,
  `ObjectNode` appear in `McpToolProvider` and `ToolDefinition` method signatures).
- **`api 'net.blantz:mcp-api:1.0.2'`** — the shared tool model (`ToolDefinition`,
  `ToolParameter` with JSON Schema types, `ToolExecutor`, `ToolErrors`) lives in the framework-free
  `mcp-api` library, package `net.blantz.mcp.api`, re-exported as `api`. Since 2.0.0 mcpserver no
  longer depends on mcpclient, so a server no longer starts an `ExternalMcpRegistry` it never uses.
  A tool whose content is marked with `ToolErrors` is reported with `isError: true`.
- No Spring Boot plugin — this is a `java-library`, not an executable JAR.

## Source layout

```
src/main/java/net/blantz/mcpserver/
├── config/
│   ├── McpAutoConfiguration.java   registers McpService + McpController (servlet web app,
│   │                               mcp.server.http not false) or StdioMcpServer (no Spring MVC, or
│   │                               mcp.server.http=false); reads mcp.server.allowed-origins
│   └── McpToolProvider.java        public SPI — toolDefinitions() required, the rest are defaults
├── controller/
│   └── McpController.java          POST/DELETE /mcp → McpService.handle; GET /mcp → 405
└── service/
    ├── McpService.java             SDK HttpServletStreamableServerTransportProvider + McpSyncServer;
    │                               Origin validator (loopback + allow-list); 12 h session sweep
    ├── SseKeepAliveResponse.java   response wrapper: ": stream-start" + ": keepalive" SSE comments
    │                               (only between events) while the SDK handles a request
    ├── JsonRpcErrorResponse.java   holds back SDK 4xx/5xx (sendError or serialized McpError) and
    │                               writes a small JSON-RPC error object instead
    ├── SessionRequest.java         request wrapper replacing Mcp-Session-Id / body (session recovery)
    ├── CapturingResponse.java      response wrapper for recovery's internal initialize
    ├── McpToolBridge.java          McpToolProvider → SDK tool/prompt specs, tools/call semantics;
    │                               sync() re-registers tools/prompts when the provider's list changes
    │                               (McpService.refreshTools(); clears the per-class catalog cache)
    │                               (ToolErrors/exception → isError), progress, server identity
    ├── StdioMcpServer.java         CommandLineRunner: reads stdin line by line, feeds the SDK session
    └── StdioTransportProvider.java single-session SDK transport writing one JSON line per message

src/test/java/net/blantz/mcpserver/
├── config/  McpAutoConfigurationTest (HTTP + stdio slices), McpToolProviderTest
├── controller/McpControllerTest   MockMvc, McpService mocked
└── service/
    ├── McpHttpIntegrationTest     real Tomcat: LangChain4j langchain4j-mcp 1.24.1-beta34 client
    │                              (auto-detect + pinned 2025-11-25/06-18/03-26): tools/list typed
    │                              schemas, tools/call success + isError, prompts; raw HTTP: version
    │                              negotiation, session 400/404/DELETE, Accept/415, GET 405, Origin,
    │                              stream-start + progress events
    ├── SessionRecoveryIntegrationTest  simulated restart (McpService swapped): raw HTTP + LangChain4j
    ├── StdioMcpServerTest, McpToolBridgeTest, McpServiceTest, SseKeepAliveResponseTest,
    │   TransportWrappersTest (error bodies, SessionRequest, CapturingResponse)
    └── TestTools                  fixture provider (echo, add[typed], fail, flagged, slow)
```

## Architecture

`McpController` and `StdioMcpServer` both depend only on `McpToolProvider`. Swap the provider to change the tool set; the transport wires itself automatically via `McpAutoConfiguration`.

```
McpAutoConfiguration
  ├── servlet web app with Spring MVC, mcp.server.http=true or absent → McpService + McpController (HTTP)
  └── no Spring MVC on the classpath, or mcp.server.http=false        → StdioMcpServer            (stdio)

McpController (@RestController, @RequestMapping("/mcp"))   [net.blantz.mcpserver.controller]
      │  delegates all logic to
McpService                                                 [net.blantz.mcpserver.service]
StdioMcpServer (CommandLineRunner)                         [net.blantz.mcpserver.service]
      │
      │  McpToolProvider (SAM interface)                   [net.blantz.mcpserver.config]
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
      └── ToolDefinition (per-tool, from mcp-api)          [net.blantz.mcp.api]
              name()          → MCP tool identifier
              description()   → LLM-readable description (appears in tools/list)
              parameters()    → List<ToolParameter> → inputSchema [net.blantz.mcp.api]
              needsNarration()→ whether the result should be LLM-narrated (default false)
              hasTool(prompt) → Predicate<String>
              executeTool(args, memoryKey) → ToolExecutor → ArrayNode  [net.blantz.mcp.api]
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

## MCP protocol

See README "Transport details". In short: HTTP negotiates 2025-03-26 / 2025-06-18 / 2025-11-25,
stdio also 2024-11-05; capabilities advertised are `tools`, `prompts` (both transports) and
`logging` (SDK-implemented). HTTP requires `Accept: application/json, text/event-stream`, validates
`Mcp-Session-Id` (400 missing / 404 unknown), answers every request on SSE (with `: stream-start` and
15 s `: keepalive` comments), returns 405 for GET, and rejects non-loopback `Origin`s not in
`mcp.server.allowed-origins` with 403. Every transport error body is a JSON-RPC error object
(`JsonRpcErrorResponse`). Opt-in `mcp.server.session-recovery=true` serves POSTs with an unknown
session id on a server-created stand-in session (internal initialize + initialized through the SDK's
public HTTP path, alias map client-id → server-id, WARN once); default false. `memoryKey` = `mcp:<session-id>` / `stdio:<session-id>`.
Progress notifications are only sent when the client supplied a `progressToken`. Tool arguments are
not schema-validated (`validateToolInputs(false)`), matching pre-SDK behaviour.

The tool and prompt catalogs are read from the provider once, when the SDK server is built (bean
creation / `StdioMcpServer.run`); tool definitions that change later are not re-announced.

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
`check`). Current actuals are ~0.996 line / 1.0 branch. Mutation testing (PIT, `./gradlew pitest`, cluster-build's weekly job) is at 100% (2026-12-02); the target is 100%, so a change should come with tests that kill its mutants.

Tests use:
- **`config/McpAutoConfigurationTest`** — two nested `@SpringBootTest` slices: HTTP mode (the
  default when spring-webmvc is present and `mcp.server.http` is not `false`) and stdio mode
  (`mcp.server.http=false`); plus `WebApplicationContextRunner` / `ApplicationContextRunner` tests of the beans each
  mode creates (PIT credits these; it doesn't credit the nested `@SpringBootTest` classes)
- **`config/McpToolProviderTest`** — tests for the interface's default methods using lambda implementations
- **`controller/McpControllerTest`** — MockMvc standalone unit tests; `McpService` is mocked
- **`service/McpHttpIntegrationTest`** — end to end on Tomcat with the LangChain4j MCP client
  (what Ai-router's mcpclient uses) plus raw-HTTP checks of sessions, Origin, Accept, negotiation
- **`service/McpServiceTest`** — Origin validator rules; **`McpToolBridgeTest`** — result mapping,
  progress, prompts, server identity; **`SseKeepAliveResponseTest`** — comment placement/errors
- **`service/StdioMcpServerTest`** — stdin/stdout simulation for the stdio transport runner

## Using in ai-router (or any Spring Boot app)

```groovy
implementation 'net.blantz:mcpserver:2.1.2'
```

Builds inside `~/git/ai/cluster-build` get the library from source; a standalone build resolves the
snapshot from the Forgejo Maven registry (apps get the repository from `net.blantz.app-conventions`;
credentials `forgejoMavenUser` / `forgejoMavenToken` in `~/.gradle/gradle.properties`).

Set the transport in `application.properties`:
```properties
# HTTP transport (default in a servlet web app with Spring MVC)
mcp.server.http=true

# Extra browser origins allowed to call /mcp (loopback and no-Origin are always allowed)
# mcp.server.allowed-origins=https://my-ui.example.com,http://lan-host:*

# Serve unknown (pre-restart) session ids instead of 404 — off by default (spec-compliant)
# mcp.server.session-recovery=true

# Stdio transport (default when Spring MVC is absent; set false to force it in a web app)
# mcp.server.http=false
```

If your app's base package doesn't include `net.blantz.mcpserver`, explicitly scan it:
```java
@SpringBootApplication
@ComponentScan({"com.yourapp", "net.blantz.mcpserver"})
public class Application { … }
```

`net.blantz.mcpserver` covers all subpackages (`config`, `controller`, `service`) so a single
scan entry is sufficient. Note that auto-configuration (`McpAutoConfiguration`) is registered via
`META-INF/spring/...AutoConfiguration.imports`, so for a standard `@SpringBootApplication` the
transport beans are wired automatically once a `McpToolProvider` bean is present.

Provide a `McpToolProvider` bean — `McpAutoConfiguration` wires it into the correct transport
automatically.

## Licence headers

Every new file carries the licence notice (cluster-build#55; the rule is in `~/git/ai/CLAUDE.md`,
"Licence headers on every new file"). Java: Spotless adds it on compile. Shell, Python, JavaScript
and TypeScript: add `# SPDX-License-Identifier: LGPL-3.0-or-later` and
`# Copyright (C) 2026 Brian Lantz` (`//` in JS/TS) after any `#!` line, or run
`python3 ../cluster-build/ops/lint/licence_headers.py apply .`. CI's lint fails a push without them.
