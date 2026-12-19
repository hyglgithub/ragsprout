package dev.pi.ai;

/**
 * Content block of a message body.
 *
 * <p>Port of pi-ai TextContent | ThinkingContent | ImageContent | ToolCall.
 * {@link ToolCall} is mutable because providers stream its arguments
 * incrementally; the others are records.</p>
 */
public sealed interface ContentPart permits TextContent, ThinkingContent, ImageContent, ToolCall {
}
