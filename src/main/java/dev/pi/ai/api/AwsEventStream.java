package dev.pi.ai.api;

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * Minimal decoder for AWS vnd.amazon.eventstream frames used by Bedrock
 * ConverseStream responses.
 */
final class AwsEventStream {

    record Event(Map<String, String> headers, byte[] payload) {
    }

    private AwsEventStream() {
    }

    static Iterator<Event> decode(InputStream input) {
        DataInputStream data = new DataInputStream(input);
        return new Iterator<>() {
            private Event next;
            private boolean loaded;
            private boolean finished;

            @Override
            public boolean hasNext() {
                if (finished) {
                    return false;
                }
                if (!loaded) {
                    try {
                        next = readFrame(data);
                        loaded = next != null;
                        if (next == null) {
                            finished = true;
                        }
                    } catch (EOFException e) {
                        finished = true;
                    } catch (IOException e) {
                        finished = true;
                        throw new IllegalStateException("Failed reading Bedrock event stream", e);
                    }
                }
                return loaded;
            }

            @Override
            public Event next() {
                if (!hasNext()) {
                    throw new NoSuchElementException();
                }
                Event result = next;
                next = null;
                loaded = false;
                return result;
            }
        };
    }

    private static Event readFrame(DataInputStream data) throws IOException {
        int totalLength = data.readInt();
        if (totalLength < 16) {
            throw new IOException("Invalid Bedrock event stream frame length: " + totalLength);
        }
        int headersLength = data.readInt();
        data.readInt();
        byte[] headerBytes = data.readNBytes(headersLength);
        int payloadLength = totalLength - 12 - headersLength - 4;
        byte[] payload = data.readNBytes(payloadLength);
        data.readNBytes(4);

        Map<String, String> headers = new LinkedHashMap<>();
        int offset = 0;
        while (offset < headerBytes.length) {
            int nameLength = headerBytes[offset++] & 0xff;
            if (nameLength == 0) {
                break;
            }
            String name = new String(headerBytes, offset, nameLength, StandardCharsets.UTF_8);
            offset += nameLength;
            if (offset >= headerBytes.length) {
                break;
            }
            int valueType = headerBytes[offset++] & 0xff;
            if (offset + 1 >= headerBytes.length) {
                break;
            }
            int valueLength = ((headerBytes[offset] & 0xff) << 8) | (headerBytes[offset + 1] & 0xff);
            offset += 2;
            String value = new String(headerBytes, offset, valueLength, StandardCharsets.UTF_8);
            offset += valueLength;
            if (valueType != 7) {
                value = value.trim();
            }
            headers.put(name, value);
        }
        return new Event(headers, payload);
    }
}