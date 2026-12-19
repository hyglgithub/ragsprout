package com.ragsprout.agent.integration;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.ragsprout.agent.config.AgentProperties;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * DeepSeek Search / Fetch API 客户端：
 * POST {baseUrl}/tools/search 与 POST {baseUrl}/tools/fetch。
 * 密钥只来自配置（DEEPSEEK_API_KEY），任何日志/异常都不输出密钥。
 */
@Slf4j
@Component
public class DeepSeekWebClient {

    private static final MediaType JSON = MediaType.parse("application/json");

    private final AgentProperties config;
    private final OkHttpClient httpClient;
    private final Gson gson = new Gson();

    public DeepSeekWebClient(AgentProperties config) {
        this.config = config;
        long timeout = config.getWebSearch().getTimeoutMs() > 0
                ? config.getWebSearch().getTimeoutMs() : 10000;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(timeout, TimeUnit.MILLISECONDS)
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .writeTimeout(timeout, TimeUnit.MILLISECONDS)
                .build();
    }

    public boolean isConfigured() {
        String key = config.getWebSearch().getDeepseek().getApiKey();
        return key != null && !key.isBlank();
    }

    /** 联网搜索；返回结果列表（空结果返回空列表，不视为错误）。 */
    public List<SearchItem> search(String query, int count, String oriQuestion) {
        requireConfigured();
        JsonObject body = new JsonObject();
        body.addProperty("query", query);
        body.addProperty("count", count);
        body.addProperty("need_content", false);
        if (oriQuestion != null && !oriQuestion.isBlank()) {
            body.addProperty("ori_question", oriQuestion);
        }
        String url = baseUrl() + "/tools/search";
        JsonObject json = postWithRetry(url, body, "联网搜索");
        List<SearchItem> items = new ArrayList<>();
        JsonElement resultsElement = json.get("results");
        if (resultsElement != null && resultsElement.isJsonArray()) {
            JsonArray results = resultsElement.getAsJsonArray();
            for (JsonElement element : results) {
                if (!element.isJsonObject()) {
                    continue;
                }
                JsonObject item = element.getAsJsonObject();
                SearchItem searchItem = new SearchItem();
                searchItem.setTitle(stringOrNull(item, "title"));
                searchItem.setUrl(stringOrNull(item, "url"));
                searchItem.setSnippet(stringOrNull(item, "snippet"));
                searchItem.setSummary(stringOrNull(item, "summary"));
                searchItem.setContent(stringOrNull(item, "content"));
                searchItem.setSiteName(stringOrNull(item, "site_name"));
                searchItem.setSiteIcon(stringOrNull(item, "site_icon"));
                searchItem.setDate(stringOrNull(item, "date"));
                try {
                    if (item.has("rerank_score") && !item.get("rerank_score").isJsonNull()
                            && item.get("rerank_score").isJsonPrimitive()) {
                        searchItem.setRerankScore(item.get("rerank_score").getAsDouble());
                    }
                } catch (Exception ignored) {
                    // 可选字段格式异常不影响结果
                }
                try {
                    if (item.has("authority") && !item.get("authority").isJsonNull()
                            && item.get("authority").isJsonPrimitive()) {
                        searchItem.setAuthority(item.get("authority").getAsInt());
                    }
                } catch (Exception ignored) {
                    // 可选字段格式异常不影响结果
                }
                items.add(searchItem);
            }
        }
        return items;
    }

    /** 抓取网页正文（Markdown）。 */
    public FetchResult fetch(String pageUrl) {
        requireConfigured();
        JsonObject body = new JsonObject();
        body.addProperty("url", pageUrl);
        String endpoint = baseUrl() + "/tools/fetch";
        JsonObject json = postWithRetry(endpoint, body, "网页抓取");
        FetchResult result = new FetchResult();
        result.setTitle(stringOrNull(json, "title"));
        result.setContent(stringOrNull(json, "content"));
        return result;
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new WebClientException("联网搜索未配置", false);
        }
    }

    private String baseUrl() {
        String url = config.getWebSearch().getDeepseek().getBaseUrl();
        if (url == null || url.isBlank()) {
            url = "https://api.deepseek.com/v1";
        }
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    private JsonObject postWithRetry(String url, JsonObject body, String label) {
        int maxRetries = Math.max(0, config.getWebSearch().getMaxRetries());
        long baseDelay = Math.max(1, config.getWebSearch().getRetryBaseDelayMs());
        WebClientException lastError = null;
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                return postOnce(url, body, label);
            } catch (WebClientException e) {
                lastError = e;
                if (!e.isRetryable() || attempt >= maxRetries) {
                    break;
                }
                long delay = baseDelay * (long) Math.pow(2, attempt);
                log.warn("{} failed (attempt {}/{}), retrying in {}ms: {}",
                        label, attempt + 1, maxRetries + 1, delay, e.getMessage());
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw lastError != null ? lastError : new WebClientException(label + "失败", false);
    }

    private JsonObject postOnce(String url, JsonObject body, String label) {
        Request request = new Request.Builder()
                .url(url)
                .addHeader("Authorization", "Bearer " + config.getWebSearch().getDeepseek().getApiKey())
                .addHeader("Content-Type", "application/json")
                .post(RequestBody.create(gson.toJson(body), JSON))
                .build();
        try (Response response = httpClient.newCall(request).execute()) {
            int code = response.code();
            String responseBody = response.body() != null ? response.body().string() : "";
            if (!response.isSuccessful()) {
                throw mapHttpError(code, responseBody, label);
            }
            JsonObject json = gson.fromJson(responseBody, JsonObject.class);
            return json != null ? json : new JsonObject();
        } catch (IOException e) {
            throw new WebClientException(mapNetworkMessage(label), true);
        }
    }

    private WebClientException mapHttpError(int code, String responseBody, String label) {
        String upstreamMessage = extractErrorMessage(responseBody);
        log.warn("{} HTTP {}: {}", label, code, upstreamMessage);
        if (code == 402) {
            return new WebClientException("联网搜索额度不足", false);
        }
        if (code == 403 && label.contains("抓取")) {
            return new WebClientException("网页抓取被安全策略拒绝", false);
        }
        if (code == 401 || code == 403) {
            return new WebClientException("联网搜索鉴权失败，请检查 DeepSeek API 配置", false);
        }
        if (code == 408 || code == 429 || code >= 500) {
            return new WebClientException(label + "服务暂时不可用，请稍后重试", true);
        }
        if (code == 404 && label.contains("抓取")) {
            return new WebClientException("网页无法访问或正文提取失败", false);
        }
        return new WebClientException(label + "请求失败（HTTP " + code + "）", false);
    }

    private String mapNetworkMessage(String label) {
        return label + "连接失败，请稍后重试";
    }

    private String extractErrorMessage(String responseBody) {
        if (responseBody == null || responseBody.isBlank()) {
            return "";
        }
        try {
            JsonObject json = gson.fromJson(responseBody, JsonObject.class);
            if (json != null && json.has("error") && json.get("error").isJsonObject()) {
                JsonObject error = json.getAsJsonObject("error");
                if (error.has("message") && !error.get("message").isJsonNull()) {
                    return error.get("message").getAsString();
                }
            }
        } catch (Exception ignored) {
            // 非 JSON 错误体，忽略
        }
        return responseBody.length() > 300 ? responseBody.substring(0, 300) : responseBody;
    }

    private static String stringOrNull(JsonObject json, String field) {
        if (json == null || !json.has(field) || json.get(field).isJsonNull()) {
            return null;
        }
        try {
            return json.get(field).getAsString();
        } catch (Exception e) {
            return null;
        }
    }

    /** DeepSeek 客户端调用异常；message 可直接展示给模型/用户。 */
    public static class WebClientException extends RuntimeException {
        private final boolean retryable;

        public WebClientException(String message, boolean retryable) {
            super(message);
            this.retryable = retryable;
        }

        public boolean isRetryable() {
            return retryable;
        }
    }

    @Data
    @NoArgsConstructor
    public static class SearchItem {
        private String title;
        private String url;
        private String snippet;
        private String summary;
        private String content;
        private String siteName;
        private String siteIcon;
        private String date;
        private Double rerankScore;
        private Integer authority;
    }

    @Data
    @NoArgsConstructor
    public static class FetchResult {
        private String title;
        private String content;
    }
}
