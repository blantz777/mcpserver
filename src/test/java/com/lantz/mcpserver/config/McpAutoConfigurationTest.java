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

    @Nested
    @SpringBootTest(
            classes = TestConfig.class,
            properties = "mcp.server.http=true")
    class HttpMode {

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

    @Nested
    @SpringBootTest(
            classes = TestConfig.class,
            properties = {
                "mcp.server.http=false",
                "spring.main.web-application-type=none"
            })
    class StdioMode {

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

    @Nested
    @SpringBootTest(
            classes = TestConfig.class,
            properties = "spring.main.web-application-type=none")
    class StdioModeDefaultProperty {

        @Autowired(required = false) StdioMcpServer stdioMcpServer;
        @Autowired(required = false) McpController mcpController;

        @Test
        void stdioIsDefaultWhenPropertyAbsent() {
            assertThat(stdioMcpServer).isNotNull();
        }

        @Test
        void httpIsNotActivatedByDefault() {
            assertThat(mcpController).isNull();
        }
    }
}
