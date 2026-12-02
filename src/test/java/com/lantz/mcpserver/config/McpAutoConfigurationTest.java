package com.lantz.mcpserver.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.lantz.mcpserver.controller.McpController;
import com.lantz.mcpserver.service.McpService;
import com.lantz.mcpserver.service.StdioMcpServer;
import java.util.List;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class McpAutoConfigurationTest {

  private static final McpToolProvider NO_TOOLS = List::of;

  @Test
  void servletAppGetsAWorkingServiceAndController() {
    new WebApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(McpAutoConfiguration.class))
        .withBean(McpToolProvider.class, () -> NO_TOOLS)
        .run(
            context -> {
              assertThat(context).hasNotFailed().doesNotHaveBean(StdioMcpServer.class);
              assertThat(context.getBean(McpService.class)).isNotNull();
              assertThat(context.getBean(McpController.class)).isNotNull();
            });
  }

  @Test
  void stdioModeGetsAStdioServer() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(McpAutoConfiguration.class))
        .withBean(McpToolProvider.class, () -> NO_TOOLS)
        .withPropertyValues("mcp.server.http=false")
        .run(
            context -> {
              assertThat(context).hasNotFailed().doesNotHaveBean(McpService.class);
              assertThat(context.getBean(StdioMcpServer.class)).isNotNull();
            });
  }

  @Configuration
  @EnableAutoConfiguration
  static class TestConfig {
    @Bean
    McpToolProvider toolProvider() {
      return List::of;
    }
  }

  /**
   * HTTP mode is the automatic default when spring-webmvc is on the classpath and mcp.server.http
   * is not explicitly set to false.
   */
  @Nested
  @SpringBootTest(classes = TestConfig.class)
  class HttpModeDefault {

    @Autowired(required = false)
    McpService mcpService;

    @Autowired(required = false)
    McpController mcpController;

    @Autowired(required = false)
    StdioMcpServer stdioMcpServer;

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
   * Stdio mode is activated by setting mcp.server.http=false explicitly — useful when running in a
   * non-HTTP subprocess context even on a web classpath.
   */
  @Nested
  @SpringBootTest(
      classes = TestConfig.class,
      properties = {"mcp.server.http=false", "spring.main.web-application-type=none"})
  class StdioModeExplicit {

    // The context starts StdioMcpServer, which reads System.in until it closes. Gradle's test JVM
    // has an empty stdin; PIT's has an open pipe, so the run blocked there for good
    // (cluster-build#29). An empty stdin, set before Spring builds the context, ends it at once.
    static {
      System.setIn(new java.io.ByteArrayInputStream(new byte[0]));
    }

    @Autowired(required = false)
    StdioMcpServer stdioMcpServer;

    @Autowired(required = false)
    McpService mcpService;

    @Autowired(required = false)
    McpController mcpController;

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
