package com.lantz.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.service.OpenAiService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * OpenAI Chat Completions endpoint — delegates all logic to {@link OpenAiService}.
 *
 * Endpoints
 * ─────────
 *   POST /v1/chat/completions — used by Continue.dev, React apps, and generic OpenAI clients
 *   GET  /v1/models           — returns all registry keys as model entries
 */
@RestController
@ConditionalOnBooleanProperty(name = "mcp.enable.openai.controller")
public class OpenAiController {

    private final OpenAiService service;

    public OpenAiController(OpenAiService service) {
        this.service = service;
    }

    @PostMapping(value = "/v1/chat/completions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chatCompletions(@RequestBody JsonNode body, HttpServletRequest req) {
        return service.handleChatCompletions(body, req);
    }

    @GetMapping(value = "/v1/models", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> listModels() {
        return service.handleListModels();
    }
}
