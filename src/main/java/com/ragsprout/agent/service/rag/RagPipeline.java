package com.ragsprout.agent.service.rag;

import com.ragsprout.agent.client.SiliconFlowClient;
import com.ragsprout.agent.config.AgentConfig;
import com.ragsprout.agent.model.AgentStep;
import com.ragsprout.agent.service.agent.AgentService;
import com.ragsprout.agent.exception.RagException;
import com.ragsprout.agent.model.ChatMessage;
import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.model.RagResponse;
import com.ragsprout.agent.model.SearchHit;
import com.ragsprout.agent.model.SearchResult;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.generation.LlmService;
import com.ragsprout.agent.service.generation.PromptService;
import com.ragsprout.agent.service.intent.IntentClassifier;
import com.ragsprout.agent.service.memory.SessionMemoryService;
import com.ragsprout.agent.service.retrieval.HybridSearchService;
import com.ragsprout.agent.service.rewrite.QueryRewriter;
import com.ragsprout.agent.service.tool.FunctionCallService;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.repository.SessionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class RagPipeline {

    private final EmbeddingService embeddingService;
    private final HybridSearchService hybridSearchService;
    private final LlmService llmService;
    private final SessionMemoryService sessionMemoryService;
    private final QueryRewriter queryRewriter;
    private final FunctionCallService functionCallService;
    private final SiliconFlowClient siliconFlowClient;
    private final PromptService promptService;
    private final IntentClassifier intentClassifier;
    private final SessionRepository sessionRepository;
    private final DocumentRepository documentRepository;
    private final AgentService agentService;
    private final AgentConfig agentConfig;

    public RagResponse execute(String question) {
        return execute(question, null);
    }

    public RagResponse execute(String question, String sessionId) {
        return execute(question, sessionId, false, false, null, false, null);
    }

    public RagResponse execute(String question, String sessionId, boolean thinking, boolean search,
                               List<String> docIds, boolean replaceLastTurn, List<?> attachments) {
        if (agentConfig != null && agentConfig.isEnabled()) {
            return agentService.execute(question, sessionId, thinking, search, docIds,
                    replaceLastTurn, attachments);
        }
        log.info("Executing legacy RAG pipeline for question: {}, sessionId: {}", question, sessionId);

        try {
            // Step 1: Load session history
            List<ChatMessage> history = (sessionId != null)
                    ? sessionMemoryService.getMessages(sessionId)
                    : List.of();

            // Step 2: Intent classification (after history, before rewrite)
            IntentClassifier.IntentResult intentResult = intentClassifier.classify(history, question);
            log.info("Detected intent: {} (confidence={})", intentResult.getIntent(), intentResult.getConfidence());

            // Step 3: Route based on intent
            RagResponse response = switch (intentResult.getIntent()) {
                case IntentClassifier.INTENT_TOOL -> handleToolIntent(question, sessionId, history);
                case IntentClassifier.INTENT_CHITCHAT -> handleChitchatIntent(question, sessionId, history, intentResult);
                case IntentClassifier.INTENT_CLARIFICATION -> handleClarificationIntent(question, sessionId, intentResult);
                default -> handleKnowledgeIntent(question, sessionId, history);
            };
            response.setIntent(intentResult.getIntent());
            return response;

        } catch (RagException e) {
            log.error("RAG pipeline failed", e);
            throw e;
        } catch (Exception e) {
            log.error("Unexpected error in RAG pipeline", e);
            throw new RagException.GenerationException("RAG pipeline failed", e);
        }
    }

    private RagResponse handleKnowledgeIntent(String question, String sessionId,
                                                List<ChatMessage> history) {
        String rewrittenQuery = queryRewriter.rewrite(history, question);
        log.debug("Rewritten query: {}", rewrittenQuery);

        double[] queryVector = embeddingService.embed(rewrittenQuery);
        List<SearchResult> searchResults = hybridSearchService.hybridSearch(
                queryVector, rewrittenQuery);

        List<Chunk> chunks = new ArrayList<>();
        if (!searchResults.isEmpty()) {
            chunks = convertToChunks(searchResults);
        }

        String systemPrompt = promptService.getSystemPrompt();
        String summary = sessionMemoryService.getSummary(sessionId);
        if (!history.isEmpty() || (summary != null && !summary.isEmpty())) {
            systemPrompt = buildSystemPromptWithHistory(history, systemPrompt, summary);
        }

        String answer;
        if (!chunks.isEmpty()) {
            String userPrompt = promptService.buildUserPrompt(chunks, question);
            answer = functionCallService.chatWithTools(systemPrompt, userPrompt);
        } else {
            answer = functionCallService.chatWithTools(systemPrompt, question);
        }

        if (!chunks.isEmpty()) {
            answer = normalizeAnswerCitations(answer, chunks);
        }
        if (sessionId != null) {
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        if (!chunks.isEmpty()) {
            response.setCitations(parseCitations(answer, chunks));
        } else {
            response.setCitations(new ArrayList<>());
        }

        persistToSqlite(sessionId, question, answer, response.getCitations());
        log.info("Knowledge intent completed successfully");
        return response;
    }

    private RagResponse handleToolIntent(String question, String sessionId,
                                         List<ChatMessage> history) {
        String systemPrompt = promptService.getSystemPrompt();
        String summary = sessionMemoryService.getSummary(sessionId);
        if (!history.isEmpty() || (summary != null && !summary.isEmpty())) {
            systemPrompt = buildSystemPromptWithHistory(history, systemPrompt, summary);
        }

        String answer = functionCallService.chatWithTools(systemPrompt, question);

        if (sessionId != null) {
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setCitations(new ArrayList<>());

        persistToSqlite(sessionId, question, answer, response.getCitations());
        log.info("Tool intent completed successfully");
        return response;
    }



    private RagResponse handleChitchatIntent(String question, String sessionId,
                                               List<ChatMessage> history,
                                               IntentClassifier.IntentResult intentResult) {
        String answer;
        if (intentResult.getReply() != null && !intentResult.getReply().isEmpty()) {
            answer = intentResult.getReply();
        } else {
            if (question.contains("你好") || question.contains("您好")) {
                answer = "您好！请问有什么可以帮您的？";
            } else if (question.contains("谢谢") || question.contains("感谢")) {
                answer = "不客气，还有其他问题随时问我。";
            } else {
                answer = "好的，如果您有任何问题，随时告诉我。";
            }
        }

        if (sessionId != null) {
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setCitations(new ArrayList<>());

        persistToSqlite(sessionId, question, answer, response.getCitations());
        log.info("Chitchat intent completed");
        return response;
    }

    private RagResponse handleClarificationIntent(String question, String sessionId,
                                                    IntentClassifier.IntentResult intentResult) {
        String answer;
        if (intentResult.getReply() != null && !intentResult.getReply().isEmpty()) {
            answer = intentResult.getReply();
        } else {
            answer = "您的问题我还不太明确，能否告诉我您想了解哪方面的信息？"
                    + "比如：产品信息、订单查询、退换货政策等。";
        }

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setCitations(new ArrayList<>());

        if (sessionId != null) {
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        persistToSqlite(sessionId, question, answer, response.getCitations());
        log.info("Clarification intent, returned guiding prompt");
        return response;
    }

    /**
     * Execute RAG without tool calling (used by SearchKnowledgeBaseTool to avoid recursion).
     */
    public RagResponse executeWithoutTools(String question) {
        log.info("Executing RAG pipeline without tools for: {}", question);

        try {
            double[] queryVector = embeddingService.embed(question);
            List<SearchResult> searchResults = hybridSearchService.hybridSearch(
                    queryVector, question);

            if (searchResults.isEmpty()) {
                RagResponse response = new RagResponse();
                response.setAnswer("未找到相关信息。");
                response.setCitations(new ArrayList<>());
                return response;
            }

            List<Chunk> chunks = convertToChunks(searchResults);
            RagResponse response = llmService.generateWithCitations(chunks, question);
            return response;

        } catch (RagException e) {
            throw e;
        } catch (Exception e) {
            throw new RagException.GenerationException("RAG pipeline failed", e);
        }
    }

    /**
     * Streaming execution with token-by-token callback and intent routing.
     */
    public void executeStreaming(String question, String sessionId,
                                  StreamCallback callback) {
        executeStreaming(question, sessionId, false, false, callback);
    }

    public void executeStreaming(String question, String sessionId, boolean thinking,
                                  StreamCallback callback) {
        executeStreaming(question, sessionId, thinking, false, callback);
    }

    /**
     * 流式执行。thinking 为 true 时，知识检索路径会开启 Qwen3 的思考模式，
     * 思考过程通过 callback.onThinking 单独下发，最终回答仍走 onToken。
     * search 为 true 时直接走知识检索，并通过 callback.onSearch 下发文档搜索结果。
     */
    public void executeStreaming(String question, String sessionId, boolean thinking,
                                  boolean search, StreamCallback callback) {
        executeStreaming(question, sessionId, thinking, search, null, callback);
    }

    /**
     * 带附件文档的流式执行：docIds 非空时跳过意图分流，并优先只在附件文档中检索，
     * 附件没有可用切片时回退到全局知识库检索。
     */
    public void executeStreaming(String question, String sessionId, boolean thinking,
                                  boolean search, List<String> docIds, StreamCallback callback) {
        executeStreaming(question, sessionId, thinking, search, docIds, false, null, callback);
    }

    /**
     * 完整流式入口：docIds 限定附件检索，attachments 为随用户消息持久化的附件元数据，
     * replaceLastTurn 为 true 时用本轮问答替换最近一轮（重新生成 / 编辑最新提问）。
     */
    public void executeStreaming(String question, String sessionId, boolean thinking,
                                  boolean search, List<String> docIds, boolean replaceLastTurn,
                                  List<?> attachments, StreamCallback callback) {
        if (agentConfig != null && agentConfig.isEnabled()) {
            agentService.executeStreaming(question, sessionId, thinking, search, docIds,
                    replaceLastTurn, attachments, callback);
            return;
        }
        log.info("Executing legacy streaming RAG pipeline for: {} (thinking={}, search={}, attachments={}, replaceLastTurn={})",
                question, thinking, search, docIds == null ? 0 : docIds.size(), replaceLastTurn);

        try {
            // Step 1: Load session history
            List<ChatMessage> history = (sessionId != null)
                    ? sessionMemoryService.getMessages(sessionId)
                    : List.of();

            String docFilter = buildDocFilter(docIds);

            // 智能搜索或带附件：显式走知识检索，跳过意图分流
            if (search || docFilter != null) {
                handleKnowledgeIntentStreaming(question, sessionId, history, thinking, search,
                        docFilter, replaceLastTurn, attachments, callback);
                return;
            }

            // Step 2: Intent classification
            IntentClassifier.IntentResult intentResult = intentClassifier.classify(history, question);
            log.info("Streaming - detected intent: {} (confidence={})",
                    intentResult.getIntent(), intentResult.getConfidence());

            // Step 3: Route based on intent
            switch (intentResult.getIntent()) {
                case IntentClassifier.INTENT_CHITCHAT:
                    handleChitchatIntentStreaming(question, sessionId, history, intentResult,
                            replaceLastTurn, attachments, callback);
                    break;
                case IntentClassifier.INTENT_CLARIFICATION:
                    handleClarificationIntentStreaming(question, sessionId, intentResult,
                            replaceLastTurn, attachments, callback);
                    break;
                case IntentClassifier.INTENT_TOOL:
                    handleToolIntentStreaming(question, sessionId, history,
                            replaceLastTurn, attachments, callback);
                    break;
                default:
                    handleKnowledgeIntentStreaming(question, sessionId, history, thinking, search,
                            null, replaceLastTurn, attachments, callback);
            }

        } catch (Exception e) {
            log.error("Streaming RAG pipeline failed", e);
            callback.onError(e);
        }
    }

    /** 只接受安全的文档 ID 字符，避免拼入 Milvus 过滤表达式时出现注入问题 */
    static String buildDocFilter(List<String> docIds) {
        if (docIds == null || docIds.isEmpty()) {
            return null;
        }
        List<String> safe = new ArrayList<>();
        for (String id : docIds) {
            if (id == null) {
                continue;
            }
            String trimmed = id.trim();
            if (trimmed.matches("[A-Za-z0-9_-]{1,64}") && !safe.contains(trimmed)) {
                safe.add(trimmed);
            }
        }
        if (safe.isEmpty()) {
            return null;
        }
        return "doc_id in [" + safe.stream()
                .map(id -> "\"" + id + "\"")
                .collect(java.util.stream.Collectors.joining(", ")) + "]";
    }

    private void handleKnowledgeIntentStreaming(String question, String sessionId,
                                                 List<ChatMessage> history,
                                                 boolean thinking,
                                                 boolean search,
                                                 String docFilter,
                                                 boolean replaceLastTurn,
                                                 List<?> attachments,
                                                 StreamCallback callback) {
        String rewrittenQuery = queryRewriter.rewrite(history, question);
        log.debug("Rewritten query: {}", rewrittenQuery);

        double[] queryVector = embeddingService.embed(rewrittenQuery);
        List<SearchResult> searchResults;
        if (docFilter != null) {
            searchResults = hybridSearchService.hybridSearch(queryVector, rewrittenQuery, docFilter);
            if (searchResults == null) {
                searchResults = new ArrayList<>();
            }
            if (searchResults.isEmpty()) {
                log.info("Attached document search returned no hits, falling back to global search");
                searchResults = hybridSearchService.hybridSearch(queryVector, rewrittenQuery);
            }
        } else {
            searchResults = hybridSearchService.hybridSearch(queryVector, rewrittenQuery);
        }
        if (searchResults == null) {
            searchResults = new ArrayList<>();
        }

        // 智能搜索：把命中的分段作为文档来源先下发给界面（同时持久化，刷新后可还原来源卡片）
        List<SearchHit> streamHits = search ? toSearchHits(searchResults) : List.of();
        if (search) {
            callback.onSearch(question, streamHits);
            log.info("Document search returned {} hits for: {}", streamHits.size(), question);
        }

        List<Chunk> chunks = new ArrayList<>();
        if (!searchResults.isEmpty()) {
            chunks = convertToChunks(searchResults);
        }

        String systemPrompt = promptService.getSystemPrompt();
        String summary = sessionMemoryService.getSummary(sessionId);
        if (!history.isEmpty() || (summary != null && !summary.isEmpty())) {
            systemPrompt = buildSystemPromptWithHistory(history, systemPrompt, summary);
        }

        String userPrompt;
        if (!chunks.isEmpty()) {
            userPrompt = promptService.buildUserPrompt(chunks, question);
        } else {
            userPrompt = question;
        }

        List<Chunk> finalChunks = chunks;
        List<SearchHit> finalSearchHits = streamHits;
        StringBuilder thinkingBuffer = new StringBuilder();
        long[] thinkingWindow = new long[] {0L, 0L};
        siliconFlowClient.streamChat(systemPrompt, userPrompt, thinking,
                new SiliconFlowClient.StreamCallback() {
                    @Override
                    public void onToken(String token) {
                        if (thinkingWindow[0] > 0 && thinkingWindow[1] == 0) {
                            thinkingWindow[1] = System.currentTimeMillis();
                        }
                        callback.onToken(token);
                    }

                    @Override
                    public void onThinking(String thinkingText) {
                        if (thinkingWindow[0] == 0) {
                            thinkingWindow[0] = System.currentTimeMillis();
                        }
                        thinkingBuffer.append(thinkingText);
                        callback.onThinking(thinkingText);
                    }

                    @Override
                    public void onComplete(String fullContent,
                                           int promptTokens, int completionTokens) {
                        if (sessionId != null) {
                            if (replaceLastTurn) {
                                sessionMemoryService.removeLastTurn(sessionId);
                            }
                            sessionMemoryService.addMessage(sessionId, "user", question);
                            sessionMemoryService.addMessage(sessionId, "assistant", fullContent);
                        }

                        RagResponse response = new RagResponse();
                        response.setAnswer(fullContent);
                        response.setSessionId(sessionId);
                        if (!finalChunks.isEmpty()) {
                            response.setCitations(parseCitations(fullContent, finalChunks));
                        } else {
                            response.setCitations(new ArrayList<>());
                        }
                        if (promptTokens > 0 || completionTokens > 0) {
                            response.setUsage(new com.ragsprout.agent.model.StreamUsage(
                                    promptTokens, completionTokens));
                            log.info("Stream completed (session={}): promptTokens={}, completionTokens={}",
                                    sessionId, promptTokens, completionTokens);
                        }
                        String thinkingText = thinkingBuffer.length() > 0
                                ? thinkingBuffer.toString() : null;
                        Integer thinkingSeconds = resolveThinkingSeconds(thinkingText, thinkingWindow);
                        persistToSqlite(sessionId, question, fullContent, response.getCitations(),
                                thinkingText, thinkingSeconds,
                                finalSearchHits.isEmpty() ? null : finalSearchHits,
                                replaceLastTurn, attachments);
                        callback.onComplete(response);
                    }

                    @Override
                    public void onError(Exception e, String partialContent) {
                        String thinkingText = thinkingBuffer.length() > 0
                                ? thinkingBuffer.toString() : null;
                        persistFailedStream(sessionId, question, partialContent, thinkingText,
                                resolveThinkingSeconds(thinkingText, thinkingWindow),
                                replaceLastTurn, attachments);
                        callback.onError(e);
                    }
                });
    }

    private void handleToolIntentStreaming(String question, String sessionId,
                                            List<ChatMessage> history,
                                            boolean replaceLastTurn,
                                            List<?> attachments,
                                            StreamCallback callback) {
        String systemPrompt = promptService.getSystemPrompt();
        String summary = sessionMemoryService.getSummary(sessionId);
        if (!history.isEmpty() || (summary != null && !summary.isEmpty())) {
            systemPrompt = buildSystemPromptWithHistory(history, systemPrompt, summary);
        }

        functionCallService.chatWithToolsStreaming(systemPrompt, question,
                new SiliconFlowClient.StreamCallback() {
                    @Override
                    public void onToken(String token) {
                        callback.onToken(token);
                    }

                    @Override
                    public void onComplete(String fullContent,
                                           int promptTokens, int completionTokens) {
                        if (sessionId != null) {
                            if (replaceLastTurn) {
                                sessionMemoryService.removeLastTurn(sessionId);
                            }
                            sessionMemoryService.addMessage(sessionId, "user", question);
                            sessionMemoryService.addMessage(sessionId, "assistant", fullContent);
                        }

                        RagResponse response = new RagResponse();
                        response.setAnswer(fullContent);
                        response.setSessionId(sessionId);
                        response.setCitations(new ArrayList<>());
                        if (promptTokens > 0 || completionTokens > 0) {
                            response.setUsage(new com.ragsprout.agent.model.StreamUsage(
                                    promptTokens, completionTokens));
                            log.info("Tool stream completed (session={}): promptTokens={}, completionTokens={}",
                                    sessionId, promptTokens, completionTokens);
                        }
                        persistToSqlite(sessionId, question, fullContent, response.getCitations(),
                                null, null, null, replaceLastTurn, attachments);
                        callback.onComplete(response);
                    }

                    @Override
                    public void onError(Exception e, String partialContent) {
                        persistFailedStream(sessionId, question, partialContent, null, null,
                                replaceLastTurn, attachments);
                        callback.onError(e);
                    }
                });
    }

    private void handleChitchatIntentStreaming(String question, String sessionId,
                                                List<ChatMessage> history,
                                                IntentClassifier.IntentResult intentResult,
                                                boolean replaceLastTurn,
                                                List<?> attachments,
                                                StreamCallback callback) {
        String answer;
        if (intentResult.getReply() != null && !intentResult.getReply().isEmpty()) {
            answer = intentResult.getReply();
        } else {
            if (question.contains("你好") || question.contains("您好")) {
                answer = "您好！请问有什么可以帮您的？";
            } else if (question.contains("谢谢") || question.contains("感谢")) {
                answer = "不客气，还有其他问题随时问我。";
            } else {
                answer = "好的，如果您有任何问题，随时告诉我。";
            }
        }

        if (sessionId != null) {
            if (replaceLastTurn) {
                sessionMemoryService.removeLastTurn(sessionId);
            }
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setCitations(new ArrayList<>());

        persistToSqlite(sessionId, question, answer, response.getCitations(),
                null, null, null, replaceLastTurn, attachments);
        callback.onToken(answer);
        callback.onComplete(response);
    }

    private void handleClarificationIntentStreaming(String question, String sessionId,
                                                     IntentClassifier.IntentResult intentResult,
                                                     boolean replaceLastTurn,
                                                     List<?> attachments,
                                                     StreamCallback callback) {
        String answer;
        if (intentResult.getReply() != null && !intentResult.getReply().isEmpty()) {
            answer = intentResult.getReply();
        } else {
            answer = "您的问题我还不太明确，能否告诉我您想了解哪方面的信息？"
                    + "比如：产品信息、订单查询、退换货政策等。";
        }

        RagResponse response = new RagResponse();
        response.setAnswer(answer);
        response.setSessionId(sessionId);
        response.setCitations(new ArrayList<>());

        // 澄清轮次同样写入会话记忆，保证实时上下文与从 SQLite 恢复的历史一致
        if (sessionId != null) {
            if (replaceLastTurn) {
                sessionMemoryService.removeLastTurn(sessionId);
            }
            sessionMemoryService.addMessage(sessionId, "user", question);
            sessionMemoryService.addMessage(sessionId, "assistant", answer);
        }

        persistToSqlite(sessionId, question, answer, response.getCitations(),
                null, null, null, replaceLastTurn, attachments);
        callback.onToken(answer);
        callback.onComplete(response);
    }

    private String buildSystemPromptWithHistory(List<ChatMessage> history,
                                                  String baseSystemPrompt,
                                                  String summary) {
        StringBuilder sb = new StringBuilder(baseSystemPrompt);
        if (summary != null && !summary.isEmpty()) {
            sb.append("\n\n【对话背景摘要】\n").append(summary);
        }
        String historyText = com.ragsprout.agent.util.TextUtil.formatHistory(history,
                com.ragsprout.agent.util.TextUtil.PROMPT_HISTORY_MAX_CHARS,
                com.ragsprout.agent.util.TextUtil.PROMPT_HISTORY_MESSAGE_MAX_CHARS);
        if (!historyText.isEmpty()) {
            sb.append("\n\n【近期对话】\n").append(historyText);
        }
        return sb.toString();
    }

    private List<Chunk> convertToChunks(List<SearchResult> searchResults) {
        List<Chunk> chunks = new ArrayList<>();
        // Milvus 中 chunk 的 source 是入库时的文件名，文档重命名后不会同步；
        // 引用/来源优先使用 SQLite documents 表中的最新名称
        Map<String, String> docNames = new HashMap<>();
        for (SearchResult result : searchResults) {
            Map<String, String> metadata = result.getMetadata() != null
                    ? result.getMetadata() : Map.of();
            String source = metadata.getOrDefault("source", "unknown");
            String docId = metadata.getOrDefault("doc_id", "");
            if (!docId.isEmpty()) {
                String resolved = docNames.get(docId);
                if (resolved == null) {
                    String name = documentRepository.findNameByDocId(docId);
                    resolved = name != null ? name : "";
                    docNames.put(docId, resolved);
                }
                if (!resolved.isEmpty()) {
                    source = resolved;
                }
            }
            Chunk chunk = new Chunk();
            chunk.setId(result.getChunkId());
            chunk.setContent(result.getContent());
            chunk.setSource(source);
            chunk.setSourceUrl(metadata.getOrDefault("source_url", ""));
            chunk.setUpdateTime(java.time.LocalDate.now().toString());
            chunk.setMetadata(metadata);
            chunks.add(chunk);
        }
        return chunks;
    }

    /** 把融合检索结果转换成界面需要的文档命中；文档名与上传时间来自 SQLite documents 表。 */
    private List<SearchHit> toSearchHits(List<SearchResult> results) {
        List<SearchHit> hits = new ArrayList<>();
        Map<String, Map<String, Object>> docCache = new HashMap<>();
        for (SearchResult result : results) {
            Map<String, String> metadata = result.getMetadata() != null
                    ? result.getMetadata() : Map.of();
            String docId = metadata.getOrDefault("doc_id", "");
            Map<String, Object> doc = null;
            if (!docId.isEmpty()) {
                doc = docCache.get(docId);
                if (doc == null) {
                    doc = documentRepository.findById(docId);
                    docCache.put(docId, doc);
                }
            }
            String name = doc != null && doc.get("name") != null
                    ? String.valueOf(doc.get("name"))
                    : metadata.getOrDefault("source", "知识库文档");
            String uploadTime = doc != null && doc.get("upload_time") != null
                    ? String.valueOf(doc.get("upload_time")) : null;
            hits.add(new SearchHit(
                    docId,
                    result.getChunkId(),
                    name,
                    metadata.getOrDefault("source_url", ""),
                    result.getContent(),
                    result.getScore(),
                    uploadTime
            ));
        }
        return hits;
    }

    /**
     * 校正越界引用编号（委托 CitationService，旧链路与新 agent 链路共用）。
     */
    private String normalizeAnswerCitations(String answer, List<Chunk> chunks) {
        return CitationService.normalizeAnswerCitations(answer, chunks, promptService);
    }

    private List<RagResponse.CitationInfo> parseCitations(String answer, List<Chunk> chunks) {
        return CitationService.parseCitations(answer, chunks, promptService);
    }

    private void persistToSqlite(String sessionId, String question, String answer,
                              java.util.List<RagResponse.CitationInfo> citations) {
        persistToSqlite(sessionId, question, answer, citations, null, null, null, false, null);
    }

    /**
     * 流式中断时保存已发生的轮次：用户问题必存，已生成的部分回答（非空时）一并保存，
     * 避免刷新/重连后用户提问与已看到的内容消失。
     */
    private void persistFailedStream(String sessionId, String question, String partialAnswer,
                                     String thinking, Integer thinkingSeconds) {
        persistFailedStream(sessionId, question, partialAnswer, thinking, thinkingSeconds,
                false, null);
    }

    private void persistFailedStream(String sessionId, String question, String partialAnswer,
                                     String thinking, Integer thinkingSeconds,
                                     boolean replaceLastTurn, List<?> attachments) {
        if (sessionId == null) {
            return;
        }
        boolean hasAnswer = partialAnswer != null && !partialAnswer.isBlank();
        if (replaceLastTurn) {
            sessionMemoryService.removeLastTurn(sessionId);
        }
        sessionMemoryService.addMessage(sessionId, "user", question);
        if (hasAnswer) {
            sessionMemoryService.addMessage(sessionId, "assistant", partialAnswer);
        }
        try {
            if (replaceLastTurn) {
                sessionRepository.deleteLastTurn(sessionId);
            }
            String title = question.length() > 50 ? question.substring(0, 50) + "..." : question;
            int messageCount = sessionRepository.countMessages(sessionId) + (hasAnswer ? 2 : 1);
            sessionRepository.updateSessionOnMessage(sessionId, title, messageCount);
            sessionRepository.saveMessage(sessionId, "user", question, null,
                    null, null, null, attachments);
            if (hasAnswer) {
                sessionRepository.saveMessage(sessionId, "assistant", partialAnswer,
                        new ArrayList<>(), thinking, thinkingSeconds, null);
            }
        } catch (Exception e) {
            log.warn("Failed to persist interrupted stream to SQLite: {}", e.getMessage());
        }
    }

    private Integer resolveThinkingSeconds(String thinkingText, long[] thinkingWindow) {
        if (thinkingText == null) {
            return null;
        }
        long start = thinkingWindow[0] > 0 ? thinkingWindow[0] : System.currentTimeMillis();
        long end = thinkingWindow[1] > 0 ? thinkingWindow[1] : System.currentTimeMillis();
        return (int) Math.max(1, Math.round((end - start) / 1000.0));
    }

    /** 持久化问答；同时保存思考过程、思考耗时与智能搜索命中的文档列表，供刷新后还原 */
    private void persistToSqlite(String sessionId, String question, String answer,
                              java.util.List<RagResponse.CitationInfo> citations,
                              String thinking, Integer thinkingSeconds,
                              List<SearchHit> searchResults) {
        persistToSqlite(sessionId, question, answer, citations, thinking, thinkingSeconds,
                searchResults, false, null);
    }

    /**
     * 持久化问答。replaceLastTurn 为 true 时先删除最近一轮（重新生成/编辑最新提问），
     * attachments 为随用户消息保存的附件元数据。
     */
    private void persistToSqlite(String sessionId, String question, String answer,
                              java.util.List<RagResponse.CitationInfo> citations,
                              String thinking, Integer thinkingSeconds,
                              List<SearchHit> searchResults,
                              boolean replaceLastTurn, List<?> attachments) {
        if (sessionId == null) return;
        try {
            if (replaceLastTurn) {
                sessionRepository.deleteLastTurn(sessionId);
            }
            // Save or update session (title = first user message, truncated to 50 chars)
            String title = question.length() > 50 ? question.substring(0, 50) + "..." : question;
            // 以 SQLite 中已有消息数为基准（本轮的 user + assistant 即将写入），
            // 避免仅依赖内存会话导致重启后 message_count 失真
            int messageCount = sessionRepository.countMessages(sessionId) + 2;
            sessionRepository.updateSessionOnMessage(sessionId, title, messageCount);

            // Save user message（附带附件元数据）
            sessionRepository.saveMessage(sessionId, "user", question, null,
                    null, null, null, attachments);

            // Save assistant message with citations/thinking/search results
            sessionRepository.saveMessage(sessionId, "assistant", answer, citations,
                    thinking, thinkingSeconds, searchResults);
        } catch (Exception e) {
            log.warn("Failed to persist session to SQLite: {}", e.getMessage());
        }
    }

    public interface StreamCallback {
        void onToken(String token);

        /** 思考模式下的推理增量 */
        default void onThinking(String thinking) {
        }

        /** 智能搜索命中的知识库文档 */
        default void onSearch(String query, List<SearchHit> hits) {
        }

        /** Agent 工具执行步骤（running / success / error） */
        default void onStep(AgentStep step) {
        }

        /** 客户端停止/断开时由 SSE 层置位，agent 每轮 LLM/工具前检查 */
        default boolean isCancelled() {
            return false;
        }

        void onComplete(RagResponse response);
        void onError(Exception e);
    }
}
