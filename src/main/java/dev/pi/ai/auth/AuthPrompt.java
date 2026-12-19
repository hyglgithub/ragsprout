package dev.pi.ai.auth;

import dev.pi.ai.AbortSignal;

import java.util.List;

/**
 * Prompt shown to the user during login (port of pi-ai {@code AuthPrompt}).
 */
public sealed interface AuthPrompt {

    AbortSignal signal();

    record Text(String message, String placeholder, AbortSignal signal) implements AuthPrompt {
        public Text(String message, String placeholder, AbortSignal signal) {
            this.message = message;
            this.placeholder = placeholder;
            this.signal = signal;
        }
    }

    record Secret(String message, String placeholder, AbortSignal signal) implements AuthPrompt {
    }

    record Select(String message, List<Option> options, AbortSignal signal) implements AuthPrompt {

        public record Option(String id, String label, String description) {
        }
    }

    record ManualCode(String message, String placeholder, AbortSignal signal) implements AuthPrompt {
    }
}