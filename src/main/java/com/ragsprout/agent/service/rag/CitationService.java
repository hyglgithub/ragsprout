package com.ragsprout.agent.service.rag;

import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.model.RagResponse;
import com.ragsprout.agent.service.generation.PromptService;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识库回答的引用校正与解析（旧 RagPipeline 与新 AgentService 共用）。
 * 包含：越界编号纠正、引用支持度重映射、相邻堆砌引用折叠，以及 [n] → CitationInfo 解析。
 */
public final class CitationService {

    private static final Pattern CITATION_PATTERN = Pattern.compile("\\[(\\d+)]");

    private CitationService() {
    }

    /**
     * 校正越界引用编号：模型偶发写出超过参考资料文档数的编号（例如只有 [1] 却写 [2]）。
     * 单文档时直接改为 [1]；多文档时按标记前文与该文档文本的字符二元组重合度选择最匹配编号。
     */
    public static String normalizeAnswerCitations(String answer, List<Chunk> chunks,
                                                  PromptService promptService) {
        if (answer == null || answer.isBlank() || chunks == null || chunks.isEmpty()) {
            return answer;
        }
        List<List<Chunk>> documents = promptService.groupChunksByDocument(chunks);
        int docCount = documents.size();
        Matcher matcher = CITATION_PATTERN.matcher(answer);
        StringBuilder out = new StringBuilder();
        int last = 0;
        boolean changed = false;
        while (matcher.find()) {
            int index;
            try {
                index = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (index >= 1 && index <= docCount) {
                continue;
            }
            int replacement = docCount == 1 ? 1
                    : bestMatchingDocument(answer, matcher.start(), documents);
            out.append(answer, last, matcher.start()).append('[').append(replacement).append(']');
            last = matcher.end();
            changed = true;
        }
        String normalized = changed ? (out.append(answer, last, answer.length()).toString()) : answer;
        return collapseAdjacentCitations(refineCitationSupport(normalized, documents), documents);
    }

    /**
     * 校正“引用编号正确但指向了相似文档”的情况：当句子的字符二元组与另一篇文档的
     * （文件名 + 正文）重合度显著更高（≥1.5 倍且至少多 4 个二元组）时，把引用改指最匹配文档。
     */
    private static String refineCitationSupport(String answer, List<List<Chunk>> documents) {
        if (documents == null || documents.size() < 2 || answer == null || answer.isBlank()) {
            return answer;
        }
        int docCount = documents.size();
        List<Set<String>> docGrams = new ArrayList<>();
        for (List<Chunk> group : documents) {
            StringBuilder sb = new StringBuilder();
            for (Chunk chunk : group) {
                if (chunk.getSource() != null) {
                    sb.append(chunk.getSource()).append(' ');
                }
                if (chunk.getContent() != null) {
                    sb.append(chunk.getContent()).append('\n');
                }
            }
            docGrams.add(charBigrams(sb.toString()));
        }
        Matcher matcher = CITATION_PATTERN.matcher(answer);
        StringBuilder result = new StringBuilder();
        int last = 0;
        boolean changed = false;
        while (matcher.find()) {
            int index;
            try {
                index = Integer.parseInt(matcher.group(1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (index < 1 || index > docCount) {
                continue;
            }
            int sentenceStart = sentenceStartBefore(answer, matcher.start());
            String context = answer.substring(sentenceStart, matcher.start())
                    .replaceAll("\\[\\d+]", " ");
            Set<String> ctx = charBigrams(context);
            if (ctx.isEmpty()) {
                int scanStart = matcher.end();
                while (scanStart < answer.length() && Character.isWhitespace(answer.charAt(scanStart))) {
                    scanStart++;
                }
                int end = Math.min(answer.length(), scanStart + 120);
                for (int k = scanStart; k < end; k++) {
                    char c = answer.charAt(k);
                    if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '\n') {
                        end = k;
                        break;
                    }
                }
                String following = answer.substring(scanStart, end).replaceAll("\\[\\d+]", " ");
                ctx = charBigrams(following);
                if (ctx.isEmpty()) {
                    continue;
                }
            }
            int bestIndex = index;
            int bestScore = overlap(ctx, docGrams.get(index - 1));
            int citedScore = bestScore;
            for (int i = 0; i < docCount; i++) {
                if (i == index - 1) {
                    continue;
                }
                int score = overlap(ctx, docGrams.get(i));
                if (score > bestScore) {
                    bestScore = score;
                    bestIndex = i + 1;
                }
            }
            boolean clearlyBetter = bestScore - citedScore >= 4
                    || (bestScore - citedScore >= 2 && bestScore * 2 >= citedScore * 3);
            if (bestIndex != index && bestScore >= 6 && clearlyBetter) {
                result.append(answer, last, matcher.start()).append('[').append(bestIndex).append(']');
                last = matcher.end();
                changed = true;
            }
        }
        if (!changed) {
            return answer;
        }
        result.append(answer, last, answer.length());
        return result.toString();
    }

    /**
     * 模型偶尔在同一事实后连写多个编号（如 [1][2]）。依据该句与各文档的字符二元组重合度，
     * 只保留最直接支持该句的一个编号。
     */
    private static String collapseAdjacentCitations(String answer, List<List<Chunk>> documents) {
        if (documents == null || documents.size() < 2 || answer == null || answer.isBlank()) {
            return answer;
        }
        Pattern runPattern = Pattern.compile("\\[\\d+](?:\\s*\\[\\d+])+");
        Matcher matcher = runPattern.matcher(answer);
        if (!matcher.find()) {
            return answer;
        }
        List<Set<String>> docGrams = new ArrayList<>();
        for (List<Chunk> group : documents) {
            StringBuilder sb = new StringBuilder();
            for (Chunk chunk : group) {
                if (chunk.getSource() != null) {
                    sb.append(chunk.getSource()).append(' ');
                }
                if (chunk.getContent() != null) {
                    sb.append(chunk.getContent()).append('\n');
                }
            }
            docGrams.add(charBigrams(sb.toString()));
        }
        matcher.reset();
        StringBuilder result = new StringBuilder();
        int last = 0;
        boolean changed = false;
        while (matcher.find()) {
            List<Integer> indexes = new ArrayList<>();
            Matcher inner = CITATION_PATTERN.matcher(matcher.group());
            while (inner.find()) {
                int idx = Integer.parseInt(inner.group(1));
                if (idx >= 1 && idx <= documents.size() && !indexes.contains(idx)) {
                    indexes.add(idx);
                }
            }
            if (indexes.size() < 2) {
                continue;
            }
            int sentenceStart = sentenceStartBefore(answer, matcher.start());
            String context = answer.substring(sentenceStart, matcher.start()).replaceAll("\\[\\d+]", " ");
            Set<String> ctx = charBigrams(context);
            if (ctx.isEmpty()) {
                continue;
            }
            int bestIndex = indexes.get(0);
            int bestScore = -1;
            for (int idx : indexes) {
                int score = overlap(ctx, docGrams.get(idx - 1));
                if (score > bestScore) {
                    bestScore = score;
                    bestIndex = idx;
                }
            }
            if (indexes.size() > 1) {
                result.append(answer, last, matcher.start()).append('[').append(bestIndex).append(']');
                last = matcher.end();
                changed = true;
            }
        }
        if (!changed) {
            return answer;
        }
        result.append(answer, last, answer.length());
        return result.toString();
    }

    private static boolean isSentenceBoundary(char c) {
        return c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == ';' || c == '；';
    }

    private static int sentenceStartBefore(String text, int pos) {
        int end = pos;
        while (end > 0 && isSentenceBoundary(text.charAt(end - 1))) {
            end--;
        }
        int from = Math.max(0, end - 120);
        for (int i = end - 1; i >= from; i--) {
            char c = text.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == ';' || c == '；'
                    || c == '\n') {
                return i + 1;
            }
        }
        return from;
    }

    private static int overlap(Set<String> a, Set<String> b) {
        int count = 0;
        for (String gram : a) {
            if (b.contains(gram)) {
                count++;
            }
        }
        return count;
    }

    private static int bestMatchingDocument(String answer, int markerStart, List<List<Chunk>> documents) {
        int from = Math.max(0, markerStart - 80);
        String context = answer.substring(from, markerStart);
        Set<String> contextGrams = charBigrams(context);
        int bestIndex = 1;
        int bestScore = -1;
        for (int i = 0; i < documents.size(); i++) {
            StringBuilder docText = new StringBuilder();
            for (Chunk chunk : documents.get(i)) {
                if (chunk.getContent() != null) {
                    docText.append(chunk.getContent()).append('\n');
                }
            }
            Set<String> docGrams = charBigrams(docText.toString());
            int score = 0;
            for (String gram : contextGrams) {
                if (docGrams.contains(gram)) {
                    score++;
                }
            }
            if (score > bestScore) {
                bestScore = score;
                bestIndex = i + 1;
            }
        }
        return bestIndex;
    }

    private static Set<String> charBigrams(String text) {
        Set<String> grams = new HashSet<>();
        String compact = text == null ? "" : text.replaceAll("\\s+", "");
        for (int i = 0; i + 1 < compact.length(); i++) {
            grams.add(compact.substring(i, i + 2));
        }
        return grams;
    }

    /** 解析回答正文中的 [n] 为引用信息（按文档分组，保留首次出现顺序）。 */
    public static List<RagResponse.CitationInfo> parseCitations(String answer, List<Chunk> chunks,
                                                                PromptService promptService) {
        List<RagResponse.CitationInfo> citations = new ArrayList<>();
        Set<Integer> addedIndices = new HashSet<>();
        Matcher matcher = CITATION_PATTERN.matcher(answer);
        List<List<Chunk>> documents = promptService.groupChunksByDocument(chunks);
        while (matcher.find()) {
            int index = Integer.parseInt(matcher.group(1));
            if (index >= 1 && index <= documents.size() && !addedIndices.contains(index)) {
                List<Chunk> documentChunks = documents.get(index - 1);
                Chunk first = documentChunks.get(0);
                RagResponse.CitationInfo citation = new RagResponse.CitationInfo();
                citation.setIndex(index);
                citation.setSource(first.getSource());
                citation.setSourceUrl(first.getSourceUrl());
                citation.setChunkContent(documentChunks.stream()
                        .map(Chunk::getContent)
                        .filter(content -> content != null && !content.isBlank())
                        .collect(java.util.stream.Collectors.joining("\n\n")));
                citations.add(citation);
                addedIndices.add(index);
            }
        }
        return citations;
    }
}
