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

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import net.blantz.mcp.api.ToolDefinition;
import net.blantz.mcp.api.ToolErrors;
import net.blantz.mcp.api.ToolParameter;
import net.blantz.mcp.api.ToolParameter.Type;
import net.blantz.mcpserver.config.McpToolProvider;

/** Tool provider fixture shared by the transport tests. */
public class TestTools implements McpToolProvider {

  /** Memory keys seen by {@code echo}, in call order. */
  public final List<String> memoryKeys = new CopyOnWriteArrayList<>();

  private final ThreadLocal<Consumer<String>> progress = new ThreadLocal<>();

  static ArrayNode text(final String text) {
    final JsonNodeFactory f = JsonNodeFactory.instance;
    return f.arrayNode().add(f.objectNode().put("type", "text").put("text", text));
  }

  @Override
  public List<ToolDefinition> toolDefinitions() {
    return List.of(
        ToolDefinition.of(
            "echo",
            "Echoes its input.",
            List.of(new ToolParameter("text", "Text to echo.")),
            p -> p.contains("echo"),
            (args, key) -> {
              memoryKeys.add(key);
              return text("echo: " + args.path("text").asText());
            }),
        ToolDefinition.of(
            "add",
            "Adds two integers.",
            List.of(
                new ToolParameter("a", "First addend.", false, Type.INTEGER),
                new ToolParameter("b", "Second addend.", false, Type.INTEGER),
                new ToolParameter("negate", "Negate the sum.", true, Type.BOOLEAN),
                new ToolParameter("scale", "Scale factor.", true, Type.NUMBER)),
            p -> false,
            (args, key) -> {
              final long sum = args.path("a").asLong() + args.path("b").asLong();
              return text("sum: " + (args.path("negate").asBoolean(false) ? -sum : sum));
            }),
        ToolDefinition.of(
            "fail",
            "Always throws.",
            List.of(),
            p -> false,
            (args, key) -> {
              throw new IllegalStateException("boom");
            }),
        ToolDefinition.of(
            "flagged",
            "Returns a ToolErrors-flagged failure.",
            List.of(),
            p -> false,
            (args, key) -> ToolErrors.errorContent("relayed failure")),
        ToolDefinition.of(
            "slow",
            "Reports progress, then sleeps.",
            List.of(new ToolParameter("millis", "Sleep time.", true, Type.INTEGER)),
            p -> false,
            (args, key) -> {
              final Consumer<String> sink = progress.get();
              if (sink != null) {
                sink.accept("working");
                sink.accept("almost done");
              }
              Thread.sleep(args.path("millis").asLong(0));
              return text("done");
            }));
  }

  @Override
  public void onToolCallProgress(final Consumer<String> sink) {
    if (sink == null) {
      progress.remove();
    } else {
      progress.set(sink);
    }
  }

  @Override
  public String mcpServerName() {
    return "test-server";
  }

  @Override
  public String mcpServerVersion() {
    return "9.9.9";
  }
}
