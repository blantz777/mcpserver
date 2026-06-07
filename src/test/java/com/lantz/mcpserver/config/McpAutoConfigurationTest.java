package com.lantz.mcpserver.config;

import com.lantz.mcpserver.controller.McpController;
import com.lantz.mcpserver.service.McpService;
import com.lantz.mcpserver.service.StdioMcpServer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class McpAutoConfigurationTest {

    @Configuration
    @EnableAutoConfiguration
    static class TestConfig {
        @Bean
        McpToolProvider toolProvider() {
            return List::of;
        }
    }

    /**
     * HTTP mode is the automatic default when spring-webmvc is on the classpath
     * and mcp.server.http is not explicitly set to false.
     */
    @Nested
    @SpringBootTest(classes = TestConfig.class)
    class HttpModeDefault {

        @Autowired(required = false) McpService mcpService;
        @Autowired(required = false) McpController mcpController;
        @Autowired(required = false) StdioMcpServer stdioMcpServer;
        @Autowired McpAutoConfiguration autoConfiguration;

        @Test
        void createsMcpServiceBean() {
            assertThat(mcpService).isNotNull();
        }

        @Test
        void createsMcpControllerBean() {
            assertThat(mcpController).isNotNull();
        }

        @Test
        void doesNotCreateStdioMcpServerBean() {
            assertThat(stdioMcpServer).isNull();
        }

        @Test
        void autoConfigurationBeanIsLoaded() {
            assertThat(autoConfiguration).isNotNull();
        }
    }

    /**
     * Stdio mode is activated by setting mcp.server.http=false explicitly —
     * useful when running in a non-HTTP subprocess context even on a web classpath.
     */
    @Nested
    @SpringBootTest(
            classes = TestConfig.class,
            properties = {
                "mcp.server.http=false",
                "spring.main.web-application-type=none"
            })
    class StdioModeExplicit {

        @Autowired(required = false) StdioMcpServer stdioMcpServer;
        @Autowired(required = false) McpService mcpService;
        @Autowired(required = false) McpController mcpController;

        @Test
        void createsStdioMcpServerBean() {
            assertThat(stdioMcpServer).isNotNull();
        }

        @Test
        void doesNotCreateMcpServiceBean() {
            assertThat(mcpService).isNull();
        }

        @Test
        void doesNotCreateMcpControllerBean() {
            assertThat(mcpController).isNull();
        }
    }
}
