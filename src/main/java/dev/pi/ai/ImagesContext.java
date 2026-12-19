package dev.pi.ai;

import java.util.List;

/** Input for an image-generation request. */
public record ImagesContext(List<ContentPart> input) {

    public ImagesContext {
        input = List.copyOf(input);
    }

    public static ImagesContext of(List<ContentPart> input) {
        return new ImagesContext(input);
    }
}
