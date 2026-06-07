package com.lantz.mcpserver.config;

import com.lantz.mcpserver.controller.McpController;
import com.lantz.mcpserver.service.McpService;
import com.lantz.mcpserver.service.StdioMcpServer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot auto-configuration for the MCP server transports.
 *
 * <p>Automatically selects the correct transport:</p>
 * <ul>
 *   <li><b>HTTP mode</b> — {@code spring-webmvc} is on the classpath (default for web apps)
 *       and {@code mcp.server.http} is not explicitly {@code false}.
 *       Registers {@link McpController} at {@code POST /mcp}.</li>
 *   <li><b>Stdio mode</b> — {@code spring-webmvc} is absent <em>or</em>
 *       {@code mcp.server.http=false} is set explicitly (useful for testing stdio in a
 *       web-classpath environment). Registers {@link StdioMcpServer} as a
 *       {@link org.springframework.boot.CommandLineRunner}.</li>
 * </ul>
 *
 * <p>Both transports require a {@link McpToolProvider} bean in the application context.</p>
 *
 * <p>The two inner {@code @Configuration} classes are deliberately separate so that
 * Spring never attempts to load the return type of a {@code @Bean} method when the
 * corresponding class is absent from the classpath.</p>
 */
@AutoConfiguration
public class McpAutoConfiguration {

    /** Creates the auto-configuration entry point; transport beans are in the nested classes. */
    public McpAutoConfiguration() {}

    /**
     * Activates when {@code spring-webmvc} is on the classpath and
     * {@code mcp.server.http} is not explicitly {@code false}.
     * This is the automatic default for any Spring Boot web application.
     */
    @Configuration
    @ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
    @ConditionalOnProperty(name = "mcp.server.http", havingValue = "true", matchIfMissing = true)
    @ConditionalOnBean(McpToolProvider.class)
    static class WebMcpConfiguration {

        @Bean
        @ConditionalOnMissingBean
        McpService mcpService(McpToolProvider tools) {
            return new McpService(tools);
        }

        @Bean
        @ConditionalOnMissingBean
        McpController mcpController(McpService service) {
            return new McpController(service);
        }
    }

    /**
     * Activates when {@code spring-webmvc} is absent (non-web subprocess)
     * OR when {@code mcp.server.http=false} is set explicitly (e.g. in tests).
     */
    @Configuration
    @Conditional(StdioActiveCondition.class)
    @ConditionalOnBean(McpToolProvider.class)
    static class StdioMcpConfiguration {

        @Bean
        @ConditionalOnMissingBean
        StdioMcpServer stdioMcpServer(McpToolProvider tools) {
            return new StdioMcpServer(tools);
        }
    }

    /**
     * Stdio transport is active when either:
     * <ul>
     *   <li>{@code spring-webmvc} is not on the classpath (non-web subprocess), or</li>
     *   <li>{@code mcp.server.http=false} is set explicitly.</li>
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
