package dev.pi.ai;

import java.util.List;

/**
 * Built-in provider metadata (port of pi-ai providers/all.ts). The generated
 * per-provider model catalogs are not vendored in the TS repository itself
 * (they are produced by scripts/generate-models.ts from external data), so the
 * Java port keeps the provider registry complete while model entries are
 * registered through {@link Models} or a dynamic provider.
 */
public final class BuiltinProviders {

    private BuiltinProviders() {
    }

    public record ProviderInfo(String id, String name, String baseUrl, String api) {
    }

    public static List<ProviderInfo> builtinProviders() {
        return List.of(
                new ProviderInfo("amazon-bedrock", "Amazon Bedrock",
                        "https://bedrock-runtime.us-east-1.amazonaws.com", Models.API_BEDROCK_CONVERSE),
                new ProviderInfo("ant-ling", "Ant Ling", "https://api.ant-ling.com/v1", Models.API_OPENAI),
                new ProviderInfo("anthropic", "Anthropic", "https://api.anthropic.com", Models.API_ANTHROPIC),
                new ProviderInfo("azure-openai-responses", "Azure OpenAI", null, Models.API_AZURE_OPENAI_RESPONSES),
                new ProviderInfo("baseten", "Baseten", "https://inference.baseten.co/v1", Models.API_OPENAI),
                new ProviderInfo("cerebras", "Cerebras", "https://api.cerebras.ai/v1", Models.API_OPENAI),
                new ProviderInfo("cloudflare-ai-gateway", "Cloudflare AI Gateway", null, "cloudflare-ai-gateway"),
                new ProviderInfo("cloudflare-workers-ai", "Cloudflare Workers AI", null, Models.API_OPENAI),
                new ProviderInfo("deepseek", "DeepSeek", "https://api.deepseek.com", Models.API_OPENAI),
                new ProviderInfo("fireworks", "Fireworks", "https://api.fireworks.ai/inference", Models.API_OPENAI),
                new ProviderInfo("github-copilot", "GitHub Copilot",
                        "https://api.individual.githubcopilot.com", "github-copilot"),
                new ProviderInfo("google", "Google",
                        "https://generativelanguage.googleapis.com/v1beta", Models.API_GOOGLE_GENERATIVE_AI),
                new ProviderInfo("google-vertex", "Google Vertex AI", null, Models.API_GOOGLE_VERTEX),
                new ProviderInfo("groq", "Groq", "https://api.groq.com/openai/v1", Models.API_OPENAI),
                new ProviderInfo("huggingface", "Hugging Face", "https://router.huggingface.co/v1", Models.API_OPENAI),
                new ProviderInfo("kimi-coding", "Kimi Coding", null, Models.API_OPENAI),
                new ProviderInfo("minimax", "MiniMax", "https://api.minimax.io/anthropic", Models.API_ANTHROPIC),
                new ProviderInfo("minimax-cn", "MiniMax CN", null, Models.API_OPENAI),
                new ProviderInfo("mistral", "Mistral", "https://api.mistral.ai", Models.API_MISTRAL_CONVERSATIONS),
                new ProviderInfo("moonshotai", "Moonshot AI", null, Models.API_OPENAI),
                new ProviderInfo("moonshotai-cn", "Moonshot AI CN", null, Models.API_OPENAI),
                new ProviderInfo("nvidia", "NVIDIA", "https://integrate.api.nvidia.com/v1", Models.API_OPENAI),
                new ProviderInfo("openai", "OpenAI", "https://api.openai.com/v1", Models.API_OPENAI_RESPONSES),
                new ProviderInfo("openai-codex", "OpenAI Codex", "https://chatgpt.com/backend-api", "openai-codex"),
                new ProviderInfo("opencode", "OpenCode Zen", null, "opencode"),
                new ProviderInfo("opencode-go", "OpenCode Go", null, "opencode-go"),
                new ProviderInfo("openrouter", "OpenRouter", "https://openrouter.ai/api/v1", Models.API_OPENAI),
                new ProviderInfo("qwen-token-plan", "Qwen Token Plan",
                        "https://token-plan.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1", Models.API_OPENAI),
                new ProviderInfo("qwen-token-plan-cn", "Qwen Token Plan CN",
                        "https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1", Models.API_OPENAI),
                new ProviderInfo("qwen-token-plan-individual", "Qwen Token Plan Individual",
                        "https://token-plan.ap-southeast-1.maas.aliyuncs.com/compatible-mode/v1", Models.API_OPENAI),
                new ProviderInfo("radius", "Radius", null, "pi-messages"),
                new ProviderInfo("together", "Together", "https://api.together.ai/v1", Models.API_OPENAI),
                new ProviderInfo("vercel-ai-gateway", "Vercel AI Gateway",
                        "https://ai-gateway.vercel.sh", Models.API_ANTHROPIC),
                new ProviderInfo("xai", "xAI", "https://api.x.ai/v1", Models.API_OPENAI_RESPONSES),
                new ProviderInfo("xiaomi", "Xiaomi", "https://api.xiaomimimo.com/v1", Models.API_OPENAI),
                new ProviderInfo("xiaomi-token-plan-ams", "Xiaomi Token Plan AMS",
                        "https://token-plan-ams.xiaomimimo.com/v1", Models.API_OPENAI),
                new ProviderInfo("xiaomi-token-plan-cn", "Xiaomi Token Plan CN",
                        "https://token-plan-cn.xiaomimimo.com/v1", Models.API_OPENAI),
                new ProviderInfo("xiaomi-token-plan-sgp", "Xiaomi Token Plan SGP",
                        "https://token-plan-sgp.xiaomimimo.com/v1", Models.API_OPENAI),
                new ProviderInfo("zai", "Z.AI", "https://api.z.ai/api/coding/paas/v4", Models.API_OPENAI),
                new ProviderInfo("zai-coding-cn", "Z.AI Coding CN",
                        "https://open.bigmodel.cn/api/coding/paas/v4", Models.API_OPENAI));
    }
}
