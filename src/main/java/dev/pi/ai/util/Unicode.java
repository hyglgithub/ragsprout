package dev.pi.ai.util;

/**
 * Replaces unpaired UTF-16 surrogates with U+FFFD (port of pi-ai
 * sanitize-unicode.ts). Providers such as Anthropic reject payloads containing
 * lone surrogates, which can appear when reading files with broken encodings.
 */
public final class Unicode {

    private Unicode() {
    }

    public static String sanitizeSurrogates(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        int length = text.length();
        int i = 0;
        // Fast path: scan for the first surrogate.
        while (i < length) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) || Character.isLowSurrogate(c)) {
                break;
            }
            i++;
        }
        if (i == length) {
            return text;
        }
        StringBuilder sb = new StringBuilder(length + 16);
        sb.append(text, 0, i);
        while (i < length) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 < length && Character.isLowSurrogate(text.charAt(i + 1))) {
                    sb.append(c).append(text.charAt(i + 1));
                    i += 2;
                } else {
                    sb.append('\uFFFD');
                    i++;
                }
            } else if (Character.isLowSurrogate(c)) {
                sb.append('\uFFFD');
                i++;
            } else {
                sb.append(c);
                i++;
            }
        }
        return sb.toString();
    }
}
