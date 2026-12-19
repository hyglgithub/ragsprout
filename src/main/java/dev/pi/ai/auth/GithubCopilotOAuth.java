package dev.pi.ai.auth;

import com.fasterxml.jackson.databind.JsonNode;
import dev.pi.ai.AbortSignal;
import dev.pi.ai.util.Json;

import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GitHub Copilot device OAuth flow (port of pi-ai
 * {@code auth/oauth/github-copilot.ts}).
 */
public final class GithubCopilotOAuth implements OAuthAuth {

    private static final String CLIENT_ID = new String(Base64.getDecoder().decode("SXYxLmI1MDdhMDhjODdlY2ZlOTg="));
    private static final String API_VERSION = "2026-06-01";
    private static final String DEFAULT_DOMAIN = "github.com";
    private static final String INDIVIDUAL_API = "https://api.individual.githubcopilot.com";
    private static final Map<String, String> COPILOT_HEADERS = Map.of(
            "User-Agent", "GitHubCopilotChat/0.35.0",
            "Editor-Version", "vscode/1.107.0",
            "Editor-Plugin-Version", "copilot-chat/0.35.0",
            "Copilot-Integration-Id", "vscode-chat");

    private final Urls urlsOverride;
    private final String baseUrlOverride;

    public GithubCopilotOAuth() {
        this(null, null);
    }

    GithubCopilotOAuth(Urls urlsOverride, String baseUrlOverride) {
        this.urlsOverride = urlsOverride;
        this.baseUrlOverride = baseUrlOverride;
    }

    static GithubCopilotOAuth withUrls(String deviceCodeUrl, String accessTokenUrl,
            String copilotTokenUrl, String baseUrl) {
        return new GithubCopilotOAuth(new Urls(deviceCodeUrl, accessTokenUrl, copilotTokenUrl), baseUrl);
    }

    @Override
    public String name() {
        return "GitHub Copilot";
    }

    @Override
    public boolean isSubscription() {
        return true;
    }

    @Override
    public Credential.OAuthCredential login(AuthInteraction interaction) throws Exception {
        String input = interaction.prompt(new AuthPrompt.Text(
                "GitHub Enterprise URL/domain (blank for github.com)", "company.ghe.com", interaction.signal()));
        if (interaction.signal().isAborted()) {
            throw new AuthException("auth", "Login cancelled");
        }
        String trimmed = input == null ? "" : input.trim();
        String enterpriseDomain = normalizeDomain(trimmed);
        if (!trimmed.isEmpty() && enterpriseDomain == null) {
            throw new AuthException("auth", "Invalid GitHub Enterprise URL/domain");
        }
        String domain = enterpriseDomain == null ? DEFAULT_DOMAIN : enterpriseDomain;

        DeviceCode device = startDeviceFlow(domain, interaction.signal());
        interaction.notify(new AuthEvent.DeviceCode(device.userCode(), device.verificationUri(),
                device.interval(), device.expiresIn()));

        String githubAccessToken = pollForAccessToken(domain, device, interaction.signal());
        Credential.OAuthCredential credentials = refreshCopilotAccessToken(
                githubAccessToken, enterpriseDomain, interaction.signal());
        ModelCatalog catalog = fetchModels(credentials.access(), enterpriseDomain, interaction.signal());
        List<String> available = new ArrayList<>(catalog.availableModelIds());
        if (!catalog.policyModelIds().isEmpty()) {
            interaction.notify(new AuthEvent.Progress("Enabling models..."));
            Set<String> enabled = enableModels(credentials.access(), catalog.policyModelIds(),
                    enterpriseDomain, interaction.signal());
            enabled.forEach(id -> {
                if (!available.contains(id)) {
                    available.add(id);
                }
            });
        }
        return new Credential.OAuthCredential(credentials.refresh(), credentials.access(), credentials.expires(),
                null, enterpriseDomain, available);
    }

    @Override
    public Credential.OAuthCredential refresh(Credential.OAuthCredential credential, AbortSignal signal)
            throws Exception {
        Credential.OAuthCredential refreshed = refreshCopilotAccessToken(
                credential.refresh(), copilotEnterpriseDomain(credential), signal);
        ModelCatalog catalog = fetchModels(refreshed.access(), copilotEnterpriseDomain(credential), signal);
        return new Credential.OAuthCredential(refreshed.refresh(), refreshed.access(), refreshed.expires(),
                null, refreshed.enterpriseDomain(), catalog.availableModelIds());
    }

    @Override
    public ModelAuth toAuth(Credential.OAuthCredential credential) {
        return new ModelAuth(credential.access(), Map.of(),
                baseUrlFromToken(credential.access(), copilotEnterpriseDomain(credential)));
    }

    private DeviceCode startDeviceFlow(String domain, AbortSignal signal) throws Exception {
        Urls urls = urls(domain);
        OAuthHttp.JsonResponse response = OAuthHttp.postFormResponse(urls.deviceCodeUrl(), Map.of(
                "client_id", CLIENT_ID,
                "scope", "read:user"), Map.of("User-Agent", "GitHubCopilotChat/0.35.0"), signal, 30_000);
        if (response.status() < 200 || response.status() >= 300) {
            throw responseError("GitHub Copilot device code request failed", response);
        }
        JsonNode json = Json.parse(response.body());
        String deviceCode = json.path("device_code").asText(null);
        String userCode = json.path("user_code").asText(null);
        String verificationUri = json.path("verification_uri").asText(null);
        Long interval = json.path("interval").isNumber() ? json.path("interval").asLong() : null;
        long expiresIn = json.path("expires_in").asLong(-1);
        if (deviceCode == null || userCode == null || verificationUri == null || expiresIn < 0) {
            throw new AuthException("auth", "Invalid GitHub Copilot device code response fields");
        }
        URI parsed = URI.create(verificationUri);
        String scheme = parsed.getScheme();
        if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) {
            throw new AuthException("auth", "Untrusted verification_uri in device code response");
        }
        return new DeviceCode(deviceCode, userCode, parsed.toString(), interval, expiresIn);
    }

    private String pollForAccessToken(String domain, DeviceCode device, AbortSignal signal)
            throws Exception {
        Urls urls = urls(domain);
        return OAuthDeviceCodePoller.poll(new OAuthDeviceCodePoller.Options<>(
                device.interval(), device.expiresIn(), true, () -> {
            OAuthHttp.JsonResponse response = OAuthHttp.postFormResponse(urls.accessTokenUrl(), Map.of(
                    "client_id", CLIENT_ID,
                    "device_code", device.deviceCode(),
                    "grant_type", "urn:ietf:params:oauth:grant-type:device_code"),
                    Map.of("User-Agent", "GitHubCopilotChat/0.35.0"), signal, 30_000);
            JsonNode json = Json.tryParse(response.body());
            if (response.status() >= 200 && response.status() < 300 && json != null
                    && json.hasNonNull("access_token")) {
                return new OAuthDeviceCodePoller.PollResult.Complete<>(json.get("access_token").asText());
            }
            if (json != null && json.hasNonNull("error")) {
                String error = json.get("error").asText();
                if ("authorization_pending".equals(error)) {
                    return new OAuthDeviceCodePoller.PollResult.Pending<>();
                }
                if ("slow_down".equals(error)) {
                    Long interval = json.path("interval").isNumber() ? json.path("interval").asLong() : null;
                    return new OAuthDeviceCodePoller.PollResult.SlowDown<>(interval);
                }
                String description = json.path("error_description").asText(null);
                return new OAuthDeviceCodePoller.PollResult.Failed<>(
                        "Device flow failed: " + error + (description == null ? "" : ": " + description));
            }
            return new OAuthDeviceCodePoller.PollResult.Failed<>("Invalid device token response");
        }, signal));
    }

    private Credential.OAuthCredential refreshCopilotAccessToken(String refreshToken,
            String enterpriseDomain, AbortSignal signal) throws Exception {
        Urls urls = urls(enterpriseDomain == null ? DEFAULT_DOMAIN : enterpriseDomain);
        Map<String, String> headers = new LinkedHashMap<>(COPILOT_HEADERS);
        headers.put("Authorization", "Bearer " + refreshToken);
        OAuthHttp.JsonResponse response = OAuthHttp.getResponse(urls.copilotTokenUrl(), headers, signal, 30_000);
        if (response.status() < 200 || response.status() >= 300) {
            throw responseError("GitHub Copilot token request failed", response);
        }
        JsonNode json = Json.parse(response.body());
        String token = json.path("token").asText(null);
        long expiresAt = json.path("expires_at").asLong(-1);
        if (token == null || expiresAt < 0) {
            throw new AuthException("auth", "Invalid GitHub Copilot token response fields");
        }
        return new Credential.OAuthCredential(refreshToken, token, expiresAt * 1000 - 5 * 60 * 1000,
                null, enterpriseDomain, List.of());
    }

    private ModelCatalog fetchModels(String token, String enterpriseDomain, AbortSignal signal)
            throws Exception {
        String baseUrl = baseUrlFromToken(token, enterpriseDomain);
        Map<String, String> headers = new LinkedHashMap<>(COPILOT_HEADERS);
        headers.put("Authorization", "Bearer " + token);
        headers.put("X-GitHub-Api-Version", API_VERSION);
        OAuthHttp.JsonResponse response = OAuthHttp.getResponse(baseUrl + "/models", headers, signal, 30_000);
        if (response.status() < 200 || response.status() >= 300) {
            throw responseError("GitHub Copilot models request failed", response);
        }
        return parseModelCatalog(Json.parse(response.body()), INDIVIDUAL_API.equals(baseUrl));
    }

    private static ModelCatalog parseModelCatalog(JsonNode raw, boolean allowPolicyFallback) {
        JsonNode data = raw.path("data");
        if (!data.isArray()) {
            throw new AuthException("auth", "Invalid Copilot models response");
        }
        List<String> picker = new ArrayList<>();
        List<String> enabled = new ArrayList<>();
        List<String> policy = new ArrayList<>();
        for (JsonNode item : data) {
            String id = item.path("id").asText(null);
            if (id == null) {
                continue;
            }
            if (item.path("capabilities").path("supports").path("tool_calls").asBoolean(true) == false) {
                continue;
            }
            boolean pickerEnabled = item.path("model_picker_enabled").asBoolean(false);
            String state = item.path("policy").path("state").asText(null);
            if (pickerEnabled && !"disabled".equals(state)) {
                picker.add(id);
            }
            if ("enabled".equals(state)) {
                enabled.add(id);
            }
            if ("unconfigured".equals(state) && KNOWN_MODEL_IDS.contains(id) && (pickerEnabled || allowPolicyFallback)) {
                policy.add(id);
            }
        }
        List<String> available = picker.isEmpty() || !allowPolicyFallback ? picker : enabled;
        return new ModelCatalog(available, policy);
    }

    private Set<String> enableModels(String token, List<String> modelIds,
            String enterpriseDomain, AbortSignal signal) throws Exception {
        Set<String> enabled = new LinkedHashSet<>();
        for (String modelId : modelIds) {
            try {
                if (enableModel(token, modelId, enterpriseDomain, signal)) {
                    enabled.add(modelId);
                }
            } catch (Exception e) {
                if (signal.isAborted()) {
                    throw e;
                }
                break;
            }
        }
        return enabled;
    }

    private boolean enableModel(String token, String modelId, String enterpriseDomain,
            AbortSignal signal) throws Exception {
        String baseUrl = baseUrlFromToken(token, enterpriseDomain);
        Map<String, String> headers = new LinkedHashMap<>(COPILOT_HEADERS);
        headers.put("Authorization", "Bearer " + token);
        headers.put("openai-intent", "chat-policy");
        headers.put("x-interaction-type", "chat-policy");
        OAuthHttp.JsonResponse response = OAuthHttp.postJsonResponse(baseUrl + "/models/" + modelId + "/policy",
                Map.of("state", "enabled"), headers, signal, 30_000);
        if (response.status() == 429) {
            throw responseError("GitHub Copilot model policy request failed", response);
        }
        return response.status() >= 200 && response.status() < 300;
    }

    private String baseUrlFromToken(String token, String enterpriseDomain) {
        if (baseUrlOverride != null) {
            return baseUrlOverride;
        }
        if (token != null) {
            int start = token.indexOf("proxy-ep=");
            if (start >= 0) {
                int end = token.indexOf(';', start);
                String proxy = end < 0 ? token.substring(start + "proxy-ep=".length())
                        : token.substring(start + "proxy-ep=".length(), end);
                if (!proxy.isBlank()) {
                    String apiHost = proxy.startsWith("proxy.") ? "api." + proxy.substring("proxy.".length()) : proxy;
                    return "https://" + apiHost;
                }
            }
        }
        if (enterpriseDomain != null) {
            return "https://copilot-api." + enterpriseDomain;
        }
        return INDIVIDUAL_API;
    }

    private static String normalizeDomain(String input) {
        String trimmed = input == null ? "" : input.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        try {
            URI uri = trimmed.contains("://") ? URI.create(trimmed) : URI.create("https://" + trimmed);
            String host = uri.getHost();
            return host == null || host.isBlank() ? null : host;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String copilotEnterpriseDomain(Credential.OAuthCredential credential) {
        return credential.enterpriseDomain() == null ? null : normalizeDomain(credential.enterpriseDomain());
    }

    private Urls urls(String domain) {
        if (urlsOverride != null) {
            return urlsOverride;
        }
        return new Urls("https://" + domain + "/login/device/code",
                "https://" + domain + "/login/oauth/access_token",
                "https://api." + domain + "/copilot_internal/v2/token");
    }

    private static AuthException responseError(String message, OAuthHttp.JsonResponse response) {
        String body = response.body() == null ? "" : response.body();
        return new AuthException("auth", message + ": " + response.status()
                + (body.isBlank() ? "" : ": " + body));
    }

    private record DeviceCode(String deviceCode, String userCode, String verificationUri,
            Long interval, long expiresIn) {
    }

    private record Urls(String deviceCodeUrl, String accessTokenUrl, String copilotTokenUrl) {
    }

    private record ModelCatalog(List<String> availableModelIds, List<String> policyModelIds) {
        private ModelCatalog {
            availableModelIds = availableModelIds == null ? List.of() : List.copyOf(availableModelIds);
            policyModelIds = policyModelIds == null ? List.of() : List.copyOf(policyModelIds);
        }
    }

    private static final Set<String> KNOWN_MODEL_IDS = Set.of();
}