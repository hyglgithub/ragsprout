package dev.pi.ai;

/** Base64-encoded image content block. */
public record ImageContent(String data, String mimeType) implements ContentPart {
}
