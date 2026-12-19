package dev.pi.ai;

/**
 * Plain text content block.
 *
 * <p>{@code signature} is provider-opaque replay data. Some Google Gemini
 * streams attach a thought signature to an otherwise plain text part, and that
 * signature must be echoed back on the next turn to preserve reasoning state.</p>
 */
public record TextContent(String text, String signature) implements ContentPart {

    public TextContent(String text) {
        this(text, null);
    }
}
