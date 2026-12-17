package com.ragsprout.agent.client;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.config.SiliconFlowConfig;
import com.ragsprout.agent.exception.RagException;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class SiliconFlowClient {

    private final SiliconFlowConfig config;
    private final OkHttpClient httpClient;
    private final OkHttpClient streamClient;
    private final Gson gson;

    public SiliconFlowClient(SiliconFlowConfig config) {
        this.config = config;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build();
        this.streamClient = httpClient.newBuilder()
                .readTimeout(60, TimeUnit.SECONDS)
                .build();
        this.gson = new Gson();
    }

    private static final int MAX_RETRIES = 3;
    private static final long BASE_DELAY_MS = 1000;

    /** 408/429/5xx 属于瞬时故障，值得重试；其余 4xx 重试也不会成功 */
    private static boolean isRetryableStatus(int statusCode) {
        return statusCode == 408 || statusCode == 429 || statusCode >= 500;
    }

    private <T> T executeWithRetry(java.util.function.Supplier<T> operation, String operationName) {
        Exception lastException = null;
        long baseDelay = config.getRetryBaseDelayMs() > 0
                ? config.getRetryBaseDelayMs() : BASE_DELAY_MS;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            try {
                return operation.get();
            } catch (RagException e) {
                lastException = e;
                if (!e.isRetryable()) {
                    throw e;
                }
                if (attempt < MAX_RETRIES) {
                    long delay = baseDelay * (long) Math.pow(2, attempt);
                    log.warn("{} failed (attempt {}/{}), retrying in {}ms: {}",
                            operationName, attempt + 1, MAX_RETRIES + 1, delay, e.getMessage());
                    try {
                        Thread.sleep(delay);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw (RagException) lastException;
    }

    public List<double[]> embed(List<String> texts) {
        return executeWithRetry(() -> {
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", config.getEmbeddingModel());
            requestBody.add("input", gson.toJsonTree(texts));
            requestBody.addProperty("encoding_format", "float");

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/embeddings")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(
                            gson.toJson(requestBody),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.EmbeddingException(
                            "Embedding API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }

                String responseBody = response.body().string();
                JsonObject json = gson.fromJson(responseBody, JsonObject.class);
                JsonArray dataArray = json.getAsJsonArray("data");

                List<double[]> embeddings = new ArrayList<>();
                for (int i = 0; i < dataArray.size(); i++) {
                    JsonArray embeddingArray = dataArray.get(i)
                            .getAsJsonObject()
                            .getAsJsonArray("embedding");
                    double[] vector = new double[embeddingArray.size()];
                    for (int j = 0; j < embeddingArray.size(); j++) {
                        vector[j] = embeddingArray.get(j).getAsDouble();
                    }
                    embeddings.add(vector);
                }

                return embeddings;
            } catch (IOException e) {
                throw new RagException.EmbeddingException("Embedding API call failed", e);
            }
        }, "embed");
    }

    public String chat(String systemPrompt, String userMessage) {
        return chat(systemPrompt, userMessage, null);
    }

    public String chat(String systemPrompt, String userMessage, String model) {
        return executeWithRetry(() -> {
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", model != null ? model : config.getChatModel());
            requestBody.addProperty("temperature", 0.1);
            requestBody.addProperty("max_tokens", 1024);
            requestBody.addProperty("stream", false);

            JsonArray messages = new JsonArray();
            if (systemPrompt != null && !systemPrompt.isEmpty()) {
                JsonObject systemMsg = new JsonObject();
                systemMsg.addProperty("role", "system");
                systemMsg.addProperty("content", systemPrompt);
                messages.add(systemMsg);
            }
            JsonObject userMsg = new JsonObject();
            userMsg.addProperty("role", "user");
            userMsg.addProperty("content", userMessage);
            messages.add(userMsg);
            requestBody.add("messages", messages);

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/chat/completions")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(
                            gson.toJson(requestBody),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.GenerationException(
                            "Chat API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }
                String responseBody = response.body().string();
                JsonObject json = gson.fromJson(responseBody, JsonObject.class);
                return json.getAsJsonArray("choices")
                        .get(0).getAsJsonObject()
                        .getAsJsonObject("message")
                        .get("content").getAsString();
            } catch (IOException e) {
                throw new RagException.GenerationException("Chat API call failed", e);
            }
        }, "chat");
    }

    public String chatWithMessages(String systemPrompt, List<JsonObject> messages, String model) {
        return executeWithRetry(() -> {
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", model != null ? model : config.getChatModel());
            requestBody.addProperty("temperature", 0.1);
            requestBody.addProperty("max_tokens", 1024);

            JsonArray messagesArray = new JsonArray();
            if (systemPrompt != null && !systemPrompt.isEmpty()) {
                JsonObject sysMsg = new JsonObject();
                sysMsg.addProperty("role", "system");
                sysMsg.addProperty("content", systemPrompt);
                messagesArray.add(sysMsg);
            }
            for (JsonObject msg : messages) {
                messagesArray.add(msg);
            }
            requestBody.add("messages", messagesArray);

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/chat/completions")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(
                            gson.toJson(requestBody),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.GenerationException(
                            "Chat API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }
                String responseBody = response.body().string();
                JsonObject json = gson.fromJson(responseBody, JsonObject.class);
                return json.getAsJsonArray("choices")
                        .get(0).getAsJsonObject()
                        .getAsJsonObject("message")
                        .get("content").getAsString();
            } catch (IOException e) {
                throw new RagException.GenerationException("Chat API call failed", e);
            }
        }, "chatWithMessages");
    }

    public JsonObject chatWithTools(String systemPrompt, String userMessage,
                                     JsonArray tools, String model) {
        return executeWithRetry(() -> {
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", model != null ? model : config.getChatModel());
            requestBody.addProperty("temperature", 0.1);
            requestBody.addProperty("max_tokens", 2048);

            JsonArray messages = new JsonArray();
            if (systemPrompt != null && !systemPrompt.isEmpty()) {
                JsonObject sysMsg = new JsonObject();
                sysMsg.addProperty("role", "system");
                sysMsg.addProperty("content", systemPrompt);
                messages.add(sysMsg);
            }
            JsonObject userMsg = new JsonObject();
            userMsg.addProperty("role", "user");
            userMsg.addProperty("content", userMessage);
            messages.add(userMsg);

            requestBody.add("messages", messages);
            requestBody.add("tools", tools);
            requestBody.addProperty("tool_choice", "auto");

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/chat/completions")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(
                            gson.toJson(requestBody),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.GenerationException(
                            "Chat API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }
                String responseBody = response.body().string();
                return gson.fromJson(responseBody, JsonObject.class);
            } catch (IOException e) {
                throw new RagException.GenerationException("Chat API call failed", e);
            }
        }, "chatWithTools");
    }

    public interface StreamCallback {
        void onToken(String token);

        /** 思考模式下的推理增量；未开启或模型不支持时可以忽略 */
        default void onThinking(String thinking) {
        }

        void onComplete(String fullContent, int promptTokens, int completionTokens);
        void onError(Exception e, String partialContent);
    }

    public void streamChat(String systemPrompt, String userMessage, StreamCallback callback) {
        streamChat(systemPrompt, userMessage, false, callback);
    }

    /**
     * 流式对话。enableThinking 对应 SiliconFlow / Qwen3 的 enable_thinking，
     * 开启后先通过 reasoning_content 下发思考过程，再下发最终正文。
     */
    public void streamChat(String systemPrompt, String userMessage, boolean enableThinking,
                           StreamCallback callback) {
        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("model", config.getChatModel());
        requestBody.addProperty("temperature", 0.7);
        requestBody.addProperty("max_tokens",
                enableThinking ? config.getThinkingMaxTokens() : config.getStreamMaxTokens());
        requestBody.addProperty("stream", true);
        requestBody.addProperty("enable_thinking", enableThinking);
        requestBody.add("stream_options", gson.toJsonTree(java.util.Map.of("include_usage", true)));

        JsonArray messages = new JsonArray();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            JsonObject sysMsg = new JsonObject();
            sysMsg.addProperty("role", "system");
            sysMsg.addProperty("content", systemPrompt);
            messages.add(sysMsg);
        }
        JsonObject userMsg = new JsonObject();
        userMsg.addProperty("role", "user");
        userMsg.addProperty("content", userMessage);
        messages.add(userMsg);
        requestBody.add("messages", messages);

        executeStreamRequest("streamChat", requestBody, callback);
    }

    public void streamChatWithMessages(String systemPrompt, List<JsonObject> messages,
                                        String model, StreamCallback callback) {
        JsonObject requestBody = new JsonObject();
        requestBody.addProperty("model", model != null ? model : config.getChatModel());
        requestBody.addProperty("temperature", 0.7);
        requestBody.addProperty("max_tokens", config.getStreamMaxTokens());
        requestBody.addProperty("stream", true);
        requestBody.add("stream_options", gson.toJsonTree(java.util.Map.of("include_usage", true)));

        JsonArray messagesArray = new JsonArray();
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            JsonObject sysMsg = new JsonObject();
            sysMsg.addProperty("role", "system");
            sysMsg.addProperty("content", systemPrompt);
            messagesArray.add(sysMsg);
        }
        for (JsonObject msg : messages) {
            messagesArray.add(msg);
        }
        requestBody.add("messages", messagesArray);

        executeStreamRequest("streamChatWithMessages", requestBody, callback);
    }

    /** 单次流式请求的结果，用于判断失败后是否可以安全重试 */
    private static final class StreamAttempt {
        boolean completed;
        boolean emitted;
        boolean retryable;
        Exception error;
        String partial = "";
    }

    /**
     * 流式请求在尚未向客户端输出任何 token/thinking 之前遇到瞬时错误（429/5xx/网络）
     * 时自动重试；一旦已有输出就不再重试，避免重复内容。
     */
    private void executeStreamRequest(String operationName, JsonObject requestBody,
                                       StreamCallback callback) {
        long baseDelay = config.getRetryBaseDelayMs() > 0
                ? config.getRetryBaseDelayMs() : BASE_DELAY_MS;
        for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            StreamAttempt result = streamOnce(requestBody, callback);
            if (result.completed) {
                return;
            }
            boolean canRetry = !result.emitted && result.retryable && attempt < MAX_RETRIES;
            if (!canRetry) {
                callback.onError(result.error, result.partial);
                return;
            }
            long delay = baseDelay * (long) Math.pow(2, attempt);
            log.warn("{} failed (attempt {}/{}), retrying stream in {}ms: {}",
                    operationName, attempt + 1, MAX_RETRIES + 1, delay,
                    result.error != null ? result.error.getMessage() : "unknown");
            try {
                Thread.sleep(delay);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                callback.onError(result.error, result.partial);
                return;
            }
        }
    }

    private StreamAttempt streamOnce(JsonObject requestBody, StreamCallback callback) {
        StreamAttempt attempt = new StreamAttempt();
        StringBuilder fullContent = new StringBuilder();
        int promptTokens = 0;
        int completionTokens = 0;

        Request request = new Request.Builder()
                .url(config.getBaseUrl() + "/chat/completions")
                .addHeader("Authorization", "Bearer " + config.getApiKey())
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "text/event-stream")
                .post(RequestBody.create(
                        gson.toJson(requestBody),
                        MediaType.parse("application/json")))
                .build();

        try (Response response = streamClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                String errorBody = response.body() != null ? response.body().string() : "no body";
                attempt.error = new RuntimeException("HTTP " + response.code() + ": " + errorBody);
                attempt.retryable = isRetryableStatus(response.code());
                return attempt;
            }

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(response.body().byteStream(), StandardCharsets.UTF_8));
            String line;
            boolean streamDone = false;

            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) continue;
                if (!line.startsWith("data:")) continue;

                String data = line.substring(5);
                if (data.startsWith(" ")) data = data.substring(1);
                if ("[DONE]".equals(data)) {
                    streamDone = true;
                    break;
                }

                try {
                    JsonObject chunk = gson.fromJson(data, JsonObject.class);
                    JsonArray choices = chunk.getAsJsonArray("choices");
                    if (choices != null && !choices.isEmpty()) {
                        JsonObject choice = choices.get(0).getAsJsonObject();
                        JsonObject delta = choice.getAsJsonObject("delta");
                        // Qwen3 思考模式：reasoning_content 先于 content 到达，不并入最终回答
                        if (delta != null && delta.has("reasoning_content")) {
                            var reasoningElement = delta.get("reasoning_content");
                            if (!reasoningElement.isJsonNull()) {
                                String thinking = reasoningElement.getAsString();
                                if (!thinking.isEmpty()) {
                                    attempt.emitted = true;
                                    callback.onThinking(thinking);
                                }
                            }
                        }
                        if (delta != null && delta.has("content")) {
                            var contentElement = delta.get("content");
                            if (!contentElement.isJsonNull()) {
                                String token = contentElement.getAsString();
                                if (!token.isEmpty()) {
                                    attempt.emitted = true;
                                    fullContent.append(token);
                                    callback.onToken(token);
                                }
                            }
                        }
                    }

                    // Extract usage if present
                    if (chunk.has("usage") && !chunk.get("usage").isJsonNull()) {
                        JsonObject usage = chunk.getAsJsonObject("usage");
                        if (usage.has("prompt_tokens")) {
                            promptTokens = usage.get("prompt_tokens").getAsInt();
                        }
                        if (usage.has("completion_tokens")) {
                            completionTokens = usage.get("completion_tokens").getAsInt();
                        }
                    }
                } catch (Exception e) {
                    log.warn("Failed to parse SSE chunk: {}", data);
                }
            }

            if (streamDone) {
                attempt.completed = true;
                callback.onComplete(fullContent.toString(), promptTokens, completionTokens);
            } else {
                attempt.error = new RuntimeException("SSE stream ended without [DONE]");
                attempt.retryable = true;
                attempt.partial = fullContent.toString();
            }
        } catch (Exception e) {
            attempt.error = e;
            attempt.retryable = true;
            attempt.partial = fullContent.toString();
        }
        return attempt;
    }

    /**
     * 语音转写（OpenAI 兼容 /audio/transcriptions）。audio 为 WAV/Ogg 等音频字节。
     */
    public String transcribe(byte[] audio, String fileName, String model) {
        return executeWithRetry(() -> {
            RequestBody filePart = RequestBody.create(audio, MediaType.parse("audio/wav"));
            MultipartBody requestBody = new MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("file",
                            fileName != null && !fileName.isBlank() ? fileName : "recording.wav",
                            filePart)
                    .addFormDataPart("model",
                            model != null ? model : config.getTranscriptionModel())
                    .build();
            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/audio/transcriptions")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .post(requestBody)
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.GenerationException(
                            "Transcription API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }
                String responseBody = response.body().string();
                JsonObject json = gson.fromJson(responseBody, JsonObject.class);
                if (json == null || !json.has("text") || json.get("text").isJsonNull()) {
                    return "";
                }
                return json.get("text").getAsString();
            } catch (IOException e) {
                throw new RagException.GenerationException("Transcription API call failed", e);
            }
        }, "transcribe");
    }

    /**
     * 多模态图片理解：发送 data URL 图片与文字提示，返回模型纯文本回复。
     */
    public String vision(String systemPrompt, String userPrompt, String imageDataUrl, String model) {
        return executeWithRetry(() -> {
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model",
                    model != null && !model.isBlank() ? model : config.getVisionModel());
            requestBody.addProperty("temperature", 0.2);
            requestBody.addProperty("max_tokens",
                    config.getVisionMaxTokens() > 0 ? config.getVisionMaxTokens() : 1024);
            requestBody.addProperty("stream", false);

            JsonArray messages = new JsonArray();
            if (systemPrompt != null && !systemPrompt.isEmpty()) {
                JsonObject sysMsg = new JsonObject();
                sysMsg.addProperty("role", "system");
                sysMsg.addProperty("content", systemPrompt);
                messages.add(sysMsg);
            }
            JsonObject userMsg = new JsonObject();
            userMsg.addProperty("role", "user");
            JsonArray content = new JsonArray();
            JsonObject imagePart = new JsonObject();
            imagePart.addProperty("type", "image_url");
            JsonObject imageUrl = new JsonObject();
            imageUrl.addProperty("url", imageDataUrl);
            imagePart.add("image_url", imageUrl);
            content.add(imagePart);
            JsonObject textPart = new JsonObject();
            textPart.addProperty("type", "text");
            textPart.addProperty("text", userPrompt != null ? userPrompt : "");
            content.add(textPart);
            userMsg.add("content", content);
            messages.add(userMsg);
            requestBody.add("messages", messages);

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/chat/completions")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(
                            gson.toJson(requestBody),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.GenerationException(
                            "Vision API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }
                String responseBody = response.body().string();
                JsonObject json = gson.fromJson(responseBody, JsonObject.class);
                JsonArray choices = json.getAsJsonArray("choices");
                if (choices == null || choices.isEmpty()) {
                    return "";
                }
                JsonObject message = choices.get(0).getAsJsonObject().getAsJsonObject("message");
                if (message == null || !message.has("content") || message.get("content").isJsonNull()) {
                    return "";
                }
                return message.get("content").getAsString();
            } catch (IOException e) {
                throw new RagException.GenerationException("Vision API call failed", e);
            }
        }, "vision");
    }

    public List<RerankResult> rerank(String query, List<String> documents, int topN) {
        return executeWithRetry(() -> {
            JsonObject requestBody = new JsonObject();
            requestBody.addProperty("model", config.getRerankerModel());
            requestBody.addProperty("query", query);
            requestBody.add("documents", gson.toJsonTree(documents));
            requestBody.addProperty("top_n", topN);
            requestBody.addProperty("return_documents", true);

            Request request = new Request.Builder()
                    .url(config.getBaseUrl() + "/rerank")
                    .addHeader("Authorization", "Bearer " + config.getApiKey())
                    .addHeader("Content-Type", "application/json")
                    .post(RequestBody.create(
                            gson.toJson(requestBody),
                            MediaType.parse("application/json")))
                    .build();

            try (Response response = httpClient.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "no body";
                    throw new RagException.RetrievalException(
                            "Rerank API failed: HTTP " + response.code() + " - " + errorBody,
                            isRetryableStatus(response.code()));
                }

                String responseBody = response.body().string();
                JsonObject json = gson.fromJson(responseBody, JsonObject.class);
                JsonArray results = json.getAsJsonArray("results");

                List<RerankResult> rerankResults = new ArrayList<>();
                for (int i = 0; i < results.size(); i++) {
                    JsonObject item = results.get(i).getAsJsonObject();
                    RerankResult result = new RerankResult();
                    result.setIndex(item.get("index").getAsInt());
                    result.setScore(item.get("relevance_score").getAsDouble());

                    if (item.has("document") && item.get("document").isJsonObject()) {
                        JsonObject doc = item.getAsJsonObject("document");
                        result.setText(doc.has("text") ? doc.get("text").getAsString() : "");
                    }

                    rerankResults.add(result);
                }

                return rerankResults;
            } catch (IOException e) {
                throw new RagException.RetrievalException("Rerank API call failed", e);
            }
        }, "rerank");
    }

    @lombok.Data
    public static class RerankResult {
        private int index;
        private double score;
        private String text;
    }
}
