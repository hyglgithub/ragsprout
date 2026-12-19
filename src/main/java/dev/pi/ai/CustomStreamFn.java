package dev.pi.ai;

/**
 * Custom provider streaming implementation. Kept in pi-ai so
 * {@link Models#streamSimple} can dispatch to extension-provided APIs without
 * depending on the higher-level pi-agent module.
 */
@FunctionalInterface
public interface CustomStreamFn {

    AssistantMessageEventStream stream(Model model, Context context, StreamOptions options);
}
