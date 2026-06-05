package com.lantz.mcp.memory;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;

/**
 * Derives a stable session ID from the incoming request using a per-client strategy.
 *
 * OpenWebUI   — uses the conversation id field from the OpenAI request body
 * Claude Code — hashes the API key + hour bucket (no persistent session token in Anthropic format)
 * React apps  — reads the X-Session-Id custom header
 * Continue.dev — returns null (client sends full history; LC4j prepends it directly)
 */
@Component
public class SessionIdExtractor {

    public String extract(HttpServletRequest req, String conversationId, String apiKey) {
        // React / RN apps send an explicit session header
        String xSessionId = req.getHeader("X-Session-Id");
        if (xSessionId != null && !xSessionId.isBlank()) {
            return "react:" + xSessionId;
        }

        // OpenWebUI sends the conversation id in the request body
        if (conversationId != null && !conversationId.isBlank()) {
            return "openwebui:" + conversationId;
        }

        // Anthropic format (Claude Code) — tie memory to the API key for one-hour buckets.
        // When the key is the conventional placeholder "local", fall back to the client's
        // remote IP so each machine still gets a distinct, stable session identity.
        String requestUri = req.getRequestURI();
        if (requestUri != null && requestUri.startsWith("/v1/messages")) {
            String keyPart = (apiKey != null && !apiKey.isBlank() && !"local".equalsIgnoreCase(apiKey))
                    ? apiKey
                    : req.getRemoteAddr();   // "local" key → identify by client IP instead
            String hourBucket = String.valueOf(Instant.now().getEpochSecond() / 3600);
            return "claude:" + sha256(keyPart + ":" + hourBucket).substring(0, 16);
        }

        // Continue.dev sends the full message history in each request body — no server-side memory needed
        return null;
    }

    private String sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }
}
