package dev.pi.ai;

import java.util.ArrayList;
import java.util.List;

/** Image-generation result (port of pi-ai AssistantImages). */
public final class AssistantImages {

    public final String api;
    public final String provider;
    public String model;
    public String responseId;
    public final List<ContentPart> output = new ArrayList<>();
    public Usage usage;
    public StopReason stopReason = StopReason.STOP;
    public String errorMessage;
    public final long timestamp;

    public AssistantImages(String api, String provider, String model, long timestamp) {
        this.api = api;
        this.provider = provider;
        this.model = model;
        this.timestamp = timestamp;
    }

    public static AssistantImages pending(String api, String provider, String model) {
        return new AssistantImages(api, provider, model, System.currentTimeMillis());
    }
}
