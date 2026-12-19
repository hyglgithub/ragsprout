package dev.pi.ai;

/**
 * Reasoning content block; {@code signature} is provider-opaque replay data.
 * When {@code redacted} is true the opaque payload travels in
 * {@code signature} so it can be replayed for multi-turn continuity.
 */
public record ThinkingContent(String thinking, String signature, boolean redacted) implements ContentPart {

    public static ThinkingContent of(String thinking) {
        return new ThinkingContent(thinking, null, false);
    }
}
