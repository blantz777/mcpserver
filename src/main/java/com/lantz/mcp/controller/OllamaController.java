package com.lantz.mcp.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.lantz.mcp.service.OllamaService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * Ollama API endpoints — delegates all logic to {@link OllamaService}.
 *
 * Endpoints
 * ─────────
 *   HEAD /              — connectivity check (Ollama CLI verifies server before any call)
 *   GET  /              — returns "Ollama is running" (text/plain)
 *   POST /api/chat      — streaming chat (NDJSON)
 *   POST /api/generate  — streaming generation (NDJSON)
 *   GET  /api/tags      — model list
 *   GET  /api/version   — server version
 *   GET  /api/ps        — running models (empty list)
 *   POST /api/show      — model metadata
 *   POST /api/me        — user/auth (returns empty object)
 */
@RestController
@ConditionalOnBooleanProperty(name = "mcp.enable.ollama.controller")
    public class OllamaController {

    private final OllamaService service;

    public OllamaController(OllamaService service) {
        this.service = service;
    }

    @RequestMapping(value = "/", method = RequestMethod.HEAD)
    public ResponseEntity<Void> healthHead() {
        return ResponseEntity.ok().build();
    }

    @GetMapping(value = "/", produces = "text/plain")
    public ResponseEntity<String> health() {
        return ResponseEntity.ok("Ollama is running");
    }

    @PostMapping(value = "/api/chat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object chat(@RequestBody JsonNode body, HttpServletRequest req, HttpServletResponse res) {
        return service.handleChat(body, req, res);
    }

    @PostMapping(value = "/api/generate", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Object generate(@RequestBody JsonNode body, HttpServletResponse res) {
        return service.handleGenerate(body, res);
    }

    @GetMapping(value = "/api/tags", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> modelTags() {
        return service.handleModelTags();
    }

    @GetMapping(value = "/api/version", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> version() {
        return service.handleVersion();
    }

    @GetMapping(value = "/api/ps", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> ps() {
        return service.handlePs();
    }

    @PostMapping(value = "/api/show",
                 consumes = MediaType.APPLICATION_JSON_VALUE,
                 produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> show(@RequestBody JsonNode body) {
        return service.handleShow(body);
    }

    @PostMapping(value = "/api/me", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ObjectNode> me() {
        return service.handleMe();
    }
}
