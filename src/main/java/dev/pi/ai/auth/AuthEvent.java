package dev.pi.ai.auth;

import java.util.List;

/**
 * Login progress notification (port of pi-ai {@code AuthEvent}).
 */
public sealed interface AuthEvent {

    record Info(String message, List<AuthInfoLink> links) implements AuthEvent {
    }

    record AuthUrl(String url, String instructions) implements AuthEvent {
    }

    record DeviceCode(String userCode, String verificationUri, Long intervalSeconds,
            Long expiresInSeconds) implements AuthEvent {
    }

    record Progress(String message) implements AuthEvent {
    }

    record AuthInfoLink(String url, String label) {
    }
}