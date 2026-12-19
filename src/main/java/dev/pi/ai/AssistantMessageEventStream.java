package dev.pi.ai;

/** Stream of {@link AssistantMessageEvent}s terminating in a final message. */
public final class AssistantMessageEventStream extends EventStream<AssistantMessageEvent, AssistantMessage> {

    public AssistantMessageEventStream() {
        super(
                event -> event instanceof AssistantMessageEvent.Done || event instanceof AssistantMessageEvent.ErrorEvent,
                event -> {
                    if (event instanceof AssistantMessageEvent.Done done) {
                        return done.message();
                    }
                    if (event instanceof AssistantMessageEvent.ErrorEvent error) {
                        return error.error();
                    }
                    throw new IllegalStateException("Unexpected terminal event: " + event);
                });
    }
}
