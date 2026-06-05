package com.lantz.mcp.config;

import com.lantz.mcp.controller.McpController;
import com.lantz.mcp.service.StdioMcpServer;
import com.lantz.mcp.tools.McpToolProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot auto-configuration for the MCP server transports.
 *
 * Automatically selects the correct transport based on what is on the classpath:
 *
 *   Web application (spring-webmvc present)
 *     → {@link McpController} registered as a {@code @RestController} at {@code POST /mcp}
 *
 *   Non-web application (spring-webmvc absent, e.g. spring.main.web-application-type=none)
 *     → {@link StdioMcpServer} registered as a {@link org.springframework.boot.CommandLineRunner}
 *       that reads JSON-RPC from stdin and writes responses to stdout
 *
 * Both require a {@link McpToolProvider} bean to be present in the application context.
 * Consuming applications need only provide a {@code McpToolProvider} implementation —
 * the transport wires itself automatically.
 *
 * The two inner {@code @Configuration} classes are deliberately separate so that
 * Spring never attempts to load the return type of a {@code @Bean} method when the
 * corresponding class is absent from the classpath.
 */
@AutoConfiguration
public class McpAutoConfiguration {

    /** Creates the auto-configuration entry point; transport beans are in the nested classes. */
    public McpAutoConfiguration() {}

    /**
     * Registers {@link McpController} when Spring MVC is available.
     * Active in standard Spring Boot web applications.
     */
    @Configuration
    @ConditionalOnClass(name = "org.springframework.web.servlet.DispatcherServlet")
    @ConditionalOnBean(McpToolProvider.class)
    static class WebMcpConfiguration {

        @Bean
        @ConditionalOnMissingBean
        McpController mcpController(McpToolProvider tools) {
            return new McpController(tools);
        }
    }

    /**
     * Registers {@link StdioMcpServer} when Spring MVC is absent.
     * Active in {@code spring.main.web-application-type=none} applications
     * that are launched as a subprocess by an MCP client (e.g. Claude Code via
     * {@code java -jar server.jar}).
     */
    @Configuration
    @ConditionalOnMissingClass("org.springframework.web.servlet.DispatcherServlet")
    @ConditionalOnBean(McpToolProvider.class)
    static class StdioMcpConfiguration {

        @Bean
        @ConditionalOnMissingBean
        StdioMcpServer stdioMcpServer(McpToolProvider tools) {
            return new StdioMcpServer(tools);
        }
    }
}
