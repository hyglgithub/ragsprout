package dev.pi.ai.sse;

import java.util.ArrayList;
import java.util.List;

/**
 * Incremental server-sent-events decoder (port of pi-ai SSE helpers).
 *
 * <p>Feed raw text chunks with {@link #feed}; complete events (delimited by
 * blank lines) come out of the same call. Handles CRLF, comment lines, and
 * multi-line {@code data:} fields joined with newlines.</p>
 */
public final class SseDecoder {

    /** One decoded SSE event; {@code event} is null when only data lines were present. */
    public record SseEvent(String event, String data, List<String> raw) {
    }

    private String event;
    private final List<String> data = new ArrayList<>();
    private final List<String> raw = new ArrayList<>();
    private final StringBuilder buffer = new StringBuilder();

    /** Feeds a text chunk; returns events completed by this chunk. */
    public List<SseEvent> feed(String text) {
        buffer.append(text);
        List<SseEvent> events = new ArrayList<>();
        String remaining = buffer.toString();
        int searchFrom = 0;
        while (true) {
            int breakIndex = nextLineBreakIndex(remaining, searchFrom);
            if (breakIndex == -1) {
                break;
            }
            int nextIndex = breakIndex + 1;
            if (remaining.charAt(breakIndex) == '\r' && nextIndex < remaining.length()
                    && remaining.charAt(nextIndex) == '\n') {
                nextIndex++;
            }
            String line = remaining.substring(0, breakIndex);
            remaining = remaining.substring(nextIndex);
            searchFrom = 0;
            SseEvent decoded = decodeLine(line);
            if (decoded != null) {
                events.add(decoded);
            }
        }
        buffer.setLength(0);
        buffer.append(remaining);
        return events;
    }

    /** Flushes trailing content at end-of-stream. */
    public List<SseEvent> flush() {
        List<SseEvent> events = new ArrayList<>();
        if (buffer.length() > 0) {
            SseEvent decoded = decodeLine(buffer.toString());
            if (decoded != null) {
                events.add(decoded);
            }
            buffer.setLength(0);
        }
        SseEvent trailing = flushEvent();
        if (trailing != null) {
            events.add(trailing);
        }
        return events;
    }

    private SseEvent decodeLine(String line) {
        if (line.isEmpty()) {
            return flushEvent();
        }
        raw.add(line);
        if (line.startsWith(":")) {
            return null;
        }
        int delimiterIndex = line.indexOf(':');
        String fieldName = delimiterIndex == -1 ? line : line.substring(0, delimiterIndex);
        String value = delimiterIndex == -1 ? "" : line.substring(delimiterIndex + 1);
        if (value.startsWith(" ")) {
            value = value.substring(1);
        }
        if (fieldName.equals("event")) {
            event = value;
        } else if (fieldName.equals("data")) {
            data.add(value);
        }
        return null;
    }

    private SseEvent flushEvent() {
        if (event == null && data.isEmpty()) {
            return null;
        }
        SseEvent result = new SseEvent(event, String.join("\n", data), new ArrayList<>(raw));
        event = null;
        data.clear();
        raw.clear();
        return result;
    }

    private static int nextLineBreakIndex(String text, int from) {
        int cr = text.indexOf('\r', from);
        int lf = text.indexOf('\n', from);
        if (cr == -1) {
            return lf;
        }
        if (lf == -1) {
            return cr;
        }
        return Math.min(cr, lf);
    }
}
