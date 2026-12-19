package dev.pi.agent;

import dev.pi.ai.AssistantMessageEventStream;
import dev.pi.ai.Context;
import dev.pi.ai.Model;
import dev.pi.ai.StreamOptions;

/**
 * Stream function used by the agent loop; {@code Models.streamSimple}
 * satisfies this shape (port of pi-agent StreamFn).
 *
 * <p>Must not throw for request/model/runtime failures; failures are encoded
 * in the returned stream via a terminal error event.</p>
 */
@FunctionalInterface
public interface StreamFn {

    AssistantMessageEventStream stream(Model model, Context context, StreamOptions options);
}
