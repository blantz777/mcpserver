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
package net.blantz.mcpserver.config;

import java.util.Arrays;
import net.blantz.mcpserver.controller.McpController;
import net.blantz.mcpserver.service.McpService;
import net.blantz.mcpserver.service.StdioMcpServer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot auto-configuration for the MCP server transports.
 *
 * <p>Automatically selects the correct transport:
 *
 * <ul>
 *   <li><b>HTTP mode</b> — {@code spring-webmvc} is on the classpath (default for web apps) and
 *       {@code mcp.server.http} is not explicitly {@code false}. Registers {@link McpController} at
 *       {@code /mcp} (Streamable HTTP). Only in a servlet web application — a {@code
 *       web-application-type=none} app on a web classpath gets neither transport unless it opts
 *       into stdio. {@code Origin} headers other than loopback ones must be listed in {@code
 *       mcp.server.allowed-origins} (comma-separated; {@code *} allows all). {@code
 *       mcp.server.session-recovery=true} serves unknown session ids (e.g. after a restart) on new
 *       sessions instead of answering 404.
 *   <li><b>Stdio mode</b> — {@code spring-webmvc} is absent <em>or</em> {@code
 *       mcp.server.http=false} is set explicitly (useful for testing stdio in a web-classpath
 *       environment). Registers {@link StdioMcpServer} as a {@link
 *       org.springframework.boot.CommandLineRunner}.
 * </ul>
 *
 * <p>Both transports require a {@link McpToolProvider} bean in the application context.
 *
 * <p>The two inner {@code @Configuration} classes are deliberately separate so that Spring never
 * attempts to load the return type of a {@code @Bean} method when the corresponding class is absent
 * from the classpath.
 */
@AutoConfiguration
// Spring instantiates this class; its nested @Configuration classes are not static helpers.
@SuppressWarnings("PMD.InstantiableUtilityClass")
public class McpAutoConfiguration {

  /** Creates the auto-configuration entry point; transport beans are in the nested classes. */
  public McpAutoConfiguration() {}

  /**
   * Activates when {@code spring-webmvc} is on the classpath and {@code mcp.server.http} is not
   * explicitly {@code false}. This is the automatic default for any Spring Boot web application.
   */
  @Configuration
  @ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
  @ConditionalOnProperty(name = "mcp.server.http", havingValue = "true", matchIfMissing = true)
  @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
  @ConditionalOnBean(McpToolProvider.class)
  static class WebMcpConfiguration {

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    McpService mcpService(
        final McpToolProvider tools,
        @Value("${mcp.server.allowed-origins:}") final String allowedOrigins,
        @Value("${mcp.server.session-recovery:false}") final boolean sessionRecovery) {
      return new McpService(tools, Arrays.asList(allowedOrigins.split(",")), sessionRecovery);
    }

    @Bean
    @ConditionalOnMissingBean
    McpController mcpController(final McpService service) {
      return new McpController(service);
    }
  }

  /**
   * Activates when {@code spring-webmvc} is absent (non-web subprocess) OR when {@code
   * mcp.server.http=false} is set explicitly (e.g. in tests).
   */
  @Configuration
  @Conditional(StdioActiveCondition.class)
  @ConditionalOnBean(McpToolProvider.class)
  static class StdioMcpConfiguration {

    @Bean
    @ConditionalOnMissingBean
    StdioMcpServer stdioMcpServer(final McpToolProvider tools) {
      return new StdioMcpServer(tools);
    }
  }

  /**
   * Stdio transport is active when either:
   *
   * <ul>
   *   <li>{@code spring-webmvc} is not on the classpath (non-web subprocess), or
   *   <li>{@code mcp.server.http=false} is set explicitly.
   * </ul>
   */
  static class StdioActiveCondition extends AnyNestedCondition {

    StdioActiveCondition() {
      super(ConfigurationPhase.PARSE_CONFIGURATION);
    }

    @ConditionalOnMissingClass("org.springframework.web.servlet.DispatcherServlet")
    static class NoWebMvc {}

    @ConditionalOnProperty(name = "mcp.server.http", havingValue = "false")
    static class ExplicitStdio {}
  }
}
