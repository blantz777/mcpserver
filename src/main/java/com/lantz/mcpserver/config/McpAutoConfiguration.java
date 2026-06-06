package com.lantz.mcpserver.config;

import com.lantz.mcpserver.controller.McpController;
import com.lantz.mcpserver.service.McpService;
import com.lantz.mcpserver.service.StdioMcpServer;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Spring Boot auto-configuration for the MCP server transports.
 *
 * <p>Automatically selects the correct transport based on what is on the classpath:</p>
 * <ul>
 *   <li><b>HTTP mode</b> ({@code mcp.server.http=true}) — registers
 *       {@link McpController} as a {@code @RestController} at {@code POST /mcp}</li>
 *   <li><b>Stdio mode</b> ({@code mcp.server.http=false} or property absent) — registers
 *       {@link StdioMcpServer} as a {@link org.springframework.boot.CommandLineRunner}
 *       that reads JSON-RPC from stdin and writes responses to stdout</li>
 * </ul>
 *
 * <p>Both transports require a {@link McpToolProvider} bean in the application context.
 * Consuming applications need only provide a {@code McpToolProvider} implementation —
 * the transport wires itself automatically.</p>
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
     * Registers {@link McpController} when {@code mcp.server.http=true}.
     * Set this property in HTTP-transport Spring Boot web applications.
     */
    @Configuration
    @ConditionalOnProperty(name = "mcp.server.http", havingValue = "true")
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
     * Registers {@link StdioMcpServer} when {@code mcp.server.http} is {@code false}
     * or absent (the default). Active in subprocess MCP applications launched by an
     * MCP client (e.g. Claude Code via {@code java -jar server.jar}).
     */
    @Configuration
    @ConditionalOnProperty(name = "mcp.server.http", havingValue = "false", matchIfMissing = true)
    @ConditionalOnBean(McpToolProvider.class)
    static class StdioMcpConfiguration {

        @Bean
        @ConditionalOnMissingBean
        StdioMcpServer stdioMcpServer(McpToolProvider tools) {
            return new StdioMcpServer(tools);
        }
    }
}
