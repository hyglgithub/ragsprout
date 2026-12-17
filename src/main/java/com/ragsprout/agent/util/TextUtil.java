package com.ragsprout.agent.util;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.regex.Pattern;

public class TextUtil {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^#{1,4}\\s+");

    private TextUtil() {}

    public static boolean isMarkdown(String mimeType) {
        if (mimeType == null) return false;
        return mimeType.equals("text/markdown") || mimeType.equals("text/x-markdown") || mimeType.equals("text/x-web-markdown");
    }

    public static String cleanText(String text) {
        if (text == null) return "";

        return text
                // 1. 统一换行符
                .replaceAll("\\r\\n", "\n")
                .replaceAll("\\r", "\n")

                // 2. 关键！清洗爬虫最常见的 \u00A0 不间断空格（你之前无效的根源）
                .replace("\\u00A0", " ")
                .replace("\u00A0", " ")

                // 3. 移除不可见乱码字符
                .replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\u00AD]", "")

                // 4. 去掉每行 开头 / 结尾 的空白，并把行内的连续空格压成一个
                .replaceAll("(?m)^[ \\t]+", "")
                .replaceAll("(?m)[ \\t]+$", "")
                .replaceAll("(?m)[ \\t]{2,}", " ")

                // 5. 清洗掉 af://nxxx 这种垃圾链接（你文本里的噪音）
                .replaceAll("af://n\\d+", "")

                // 6. 核心：把所有连续空行 → 只保留 1 个空行
                .replaceAll("(\n\\s*){2,}", "\n\n")

                // 7. 最终清理首尾空白
                .trim();
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;

        int chineseChars = 0;
        int otherChars = 0;

        for (char c : text.toCharArray()) {
            if (Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN) {
                chineseChars++;
            } else if (!Character.isWhitespace(c)) {
                otherChars++;
            }
        }

        return (int) (chineseChars * 1.5 + otherChars / 4.0);
    }

    /** 按 UTF-8 字节数截断字符串，保证不会切断多字节字符（用于 Milvus VarChar 字节上限） */
    public static String truncateUtf8(String value, int maxBytes) {
        if (value == null) {
            return "";
        }
        if (maxBytes <= 0) {
            return "";
        }
        if (value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= maxBytes) {
            return value;
        }
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < value.length(); ) {
            int codePoint = value.codePointAt(i);
            int charCount = Character.charCount(codePoint);
            byte[] encoded = new String(Character.toChars(codePoint))
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (used + encoded.length > maxBytes) {
                break;
            }
            used += encoded.length;
            sb.appendCodePoint(codePoint);
            i += charCount;
        }
        return sb.toString();
    }
    public static List<String> recursiveChunk(String text, int chunkSize, int overlap) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isEmpty()) return chunks;
        
        String[] separators = {"\n\n", "\n", "。", ".", "！", "!", "？", "?"};
        recursiveSplit(text, separators, 0, chunkSize, overlap, chunks);

        return chunks;
    }

    public static List<String> markdownChunk(String text, int chunkSize, int overlap) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isEmpty()) return chunks;

        String[] lines = text.split("\n");
        Section root = parseSectionTree(lines);
        int safeOverlap = overlap <= 0 ? 0 : Math.min(overlap, Math.max(0, chunkSize / 4));
        flattenTree(root, "", chunkSize, safeOverlap, chunks);
        return chunks;
    }

    private static class Section {
        String heading;       // full heading line, e.g. "## Auth"
        StringBuilder intro;  // content before first child heading
        List<Section> children;

        Section(String heading) {
            this.heading = heading;
            this.intro = new StringBuilder();
            this.children = new ArrayList<>();
        }

        int level() {
            if (heading == null) return 0;
            int count = 0;
            for (char c : heading.toCharArray()) {
                if (c == '#') count++;
                else break;
            }
            return count;
        }
    }

    private static Section parseSectionTree(String[] lines) {
        Section root = new Section(null);
        Deque<Section> stack = new ArrayDeque<>();
        stack.push(root);
        // 围栏代码块（``` / ~~~）里的 # 注释不是 Markdown 标题
        String fence = null;

        for (String line : lines) {
            String leadingTrimmed = line.stripLeading();
            if (fence == null && (leadingTrimmed.startsWith("```") || leadingTrimmed.startsWith("~~~"))) {
                fence = leadingTrimmed.startsWith("```") ? "```" : "~~~";
                stack.peek().intro.append(line).append("\n");
                continue;
            }
            if (fence != null) {
                stack.peek().intro.append(line).append("\n");
                if (leadingTrimmed.startsWith(fence)) {
                    fence = null;
                }
                continue;
            }
            if (HEADING_PATTERN.matcher(line).find()) {
                int level = countHashes(line);
                Section section = new Section(line);

                // Pop back to parent level
                while (stack.size() > 1 && stack.peek().level() >= level) {
                    stack.pop();
                }
                stack.peek().children.add(section);
                stack.push(section);
            } else {
                stack.peek().intro.append(line).append("\n");
            }
        }
        return root;
    }

    private static void flattenTree(Section node, String parentPrefix, int chunkSize, int overlap,
                                    List<String> chunks) {
        if (node.heading == null) {
            // Root node: just process children
            String intro = node.intro.toString().trim();
            if (!intro.isEmpty()) {
                addBodyChunks("", intro, chunkSize, overlap, chunks);
            }
            for (Section child : node.children) {
                flattenTree(child, "", chunkSize, overlap, chunks);
            }
            return;
        }

        String prefix = parentPrefix + node.heading + "\n";
        String fullText = getSectionText(node, parentPrefix);
        if (fullText.length() <= chunkSize) {
            // Whole section fits → emit as one chunk with all parent headings
            chunks.add(fullText);
            return;
        }

        // 整个小节超长：标题下的正文按预算拆分（每段保留标题前缀），再递归子标题
        String intro = node.intro.toString().trim();
        if (!intro.isEmpty()) {
            addBodyChunks(prefix, intro, chunkSize, overlap, chunks);
        } else if (node.children.isEmpty()) {
            // 只有标题没有正文（标题层级前缀本身超长，极少见）：截断到预算内
            chunks.add(prefix.substring(0, Math.min(prefix.length(), chunkSize)).trim());
        }
        for (Section child : node.children) {
            flattenTree(child, prefix, chunkSize, overlap, chunks);
        }
    }

    /**
     * 把标题下的正文拆分为不超过 chunkSize 的片段，每个片段都带上标题前缀。
     * 保证单块长度不超过 chunkSize（Milvus chunk_text 有字节上限，不能整段写入超长小节）。
     */
    private static void addBodyChunks(String prefix, String body, int chunkSize, int overlap,
                                      List<String> chunks) {
        String effectivePrefix = prefix;
        if (effectivePrefix.length() > chunkSize / 2) {
            effectivePrefix = effectivePrefix.substring(0, Math.max(0, chunkSize / 2));
        }
        // 正文中的 Markdown 表格按行拆分并重复表头，普通段落仍按递归分隔符拆分
        String[] lines = body.split("\n", -1);
        StringBuilder textBuffer = new StringBuilder();
        int i = 0;
        while (i < lines.length) {
            int tableEnd = findTableEnd(lines, i);
            if (tableEnd > i) {
                flushTextPart(effectivePrefix, textBuffer, chunkSize, overlap, chunks);
                addTableChunks(effectivePrefix,
                        java.util.Arrays.asList(lines).subList(i, tableEnd), chunkSize, chunks);
                i = tableEnd;
            } else {
                textBuffer.append(lines[i]).append("\n");
                i++;
            }
        }
        flushTextPart(effectivePrefix, textBuffer, chunkSize, overlap, chunks);
    }

    private static void flushTextPart(String effectivePrefix, StringBuilder buffer, int chunkSize,
                                      int overlap, List<String> chunks) {
        String text = buffer.toString().trim();
        buffer.setLength(0);
        if (text.isEmpty()) {
            return;
        }
        int budget = Math.max(32, chunkSize - effectivePrefix.length());
        int partOverlap = Math.min(overlap, budget / 4);
        List<String> parts = recursiveChunk(text, budget, partOverlap);
        for (String part : parts) {
            String piece = (effectivePrefix + part).trim();
            if (piece.length() > chunkSize) {
                piece = piece.substring(0, chunkSize).trim();
            }
            if (!piece.isEmpty()) {
                chunks.add(piece);
            }
        }
    }

    /** 从 start 开始若是一张 Markdown 表格（表头 + 分隔行 + 数据行），返回表格结束后的行下标，否则返回 start */
    private static int findTableEnd(String[] lines, int start) {
        String header = lines[start].trim();
        if (!header.contains("|") || start + 1 >= lines.length || !isTableSeparator(lines[start + 1])) {
            return start;
        }
        int end = start + 2;
        while (end < lines.length && lines[end].trim().contains("|")) {
            end++;
        }
        return end;
    }

    private static boolean isTableSeparator(String line) {
        String trimmed = line.trim();
        if (trimmed.length() < 3 || !trimmed.contains("|") || !trimmed.contains("-")) {
            return false;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c != '|' && c != ':' && c != '-' && c != ' ' && c != '\t') {
                return false;
            }
        }
        return true;
    }

    /**
     * 拆分 Markdown 表格：每个片段都带标题前缀、表头和分隔行，数据行保持完整；
     * 单行超长时才把该行按预算拆成多个带表头的片段。
     */
    private static void addTableChunks(String prefix, List<String> tableLines, int chunkSize,
                                       List<String> chunks) {
        String headerBlock = prefix + tableLines.get(0).trim() + "\n" + tableLines.get(1).trim();
        int headerLen = headerBlock.length();
        if (headerLen > chunkSize - 16) {
            // 表头本身超长，退化为普通文本拆分
            flushTextPart(prefix, new StringBuilder(String.join("\n", tableLines)), chunkSize, 0, chunks);
            return;
        }
        StringBuilder current = new StringBuilder(headerBlock);
        boolean hasRows = false;
        for (int r = 2; r < tableLines.size(); r++) {
            String row = tableLines.get(r).trim();
            if (row.isEmpty()) {
                continue;
            }
            if (current.length() + 1 + row.length() <= chunkSize) {
                current.append("\n").append(row);
                hasRows = true;
                continue;
            }
            if (hasRows) {
                chunks.add(current.toString().trim());
                current = new StringBuilder(headerBlock);
                hasRows = false;
            }
            if (headerLen + 1 + row.length() <= chunkSize) {
                current.append("\n").append(row);
                hasRows = true;
            } else {
                int budget = Math.max(16, chunkSize - headerLen - 1);
                String remainder = row;
                while (!remainder.isEmpty()) {
                    int cut = Math.min(budget, remainder.length());
                    if (cut < remainder.length() && Character.isHighSurrogate(remainder.charAt(cut - 1))) {
                        cut--;
                    }
                    chunks.add((headerBlock + "\n" + remainder.substring(0, cut)).trim());
                    remainder = remainder.substring(cut);
                }
            }
        }
        if (hasRows) {
            chunks.add(current.toString().trim());
        }
    }

    private static String getSectionText(Section node, String parentPrefix) {
        StringBuilder sb = new StringBuilder();
        if (node.heading != null) {
            sb.append(parentPrefix).append(node.heading).append("\n");
        }
        String intro = node.intro.toString().trim();
        if (!intro.isEmpty()) {
            sb.append(intro).append("\n");
        }
        String childPrefix = (node.heading != null) ? parentPrefix + node.heading + "\n" : parentPrefix;
        for (Section child : node.children) {
            sb.append(getSectionText(child, childPrefix));
        }
        return sb.toString().trim();
    }

    private static int countHashes(String line) {
        int count = 0;
        for (char c : line.toCharArray()) {
            if (c == '#') count++;
            else break;
        }
        return count;
    }

    /** 系统提示词里"近期对话"的总字符预算与单条消息字符上限 */
    public static final int PROMPT_HISTORY_MAX_CHARS = 3000;
    public static final int PROMPT_HISTORY_MESSAGE_MAX_CHARS = 800;
    /** 意图分类 / 查询改写提示词里历史记录的总字符预算与单条消息字符上限 */
    public static final int CONTEXT_HISTORY_MAX_CHARS = 1500;
    public static final int CONTEXT_HISTORY_MESSAGE_MAX_CHARS = 400;

    /**
     * 把对话历史格式化为提示词文本：超出总预算时从最旧的消息开始丢弃，
     * 单条消息过长时截断，保证至少保留最近一条消息。
     */
    public static String formatHistory(List<com.ragsprout.agent.model.ChatMessage> history,
                                       int maxTotalChars, int maxMessageChars) {
        if (history == null || history.isEmpty() || maxTotalChars <= 0) {
            return "";
        }
        Deque<String> kept = new ArrayDeque<>();
        int used = 0;
        for (int i = history.size() - 1; i >= 0; i--) {
            com.ragsprout.agent.model.ChatMessage msg = history.get(i);
            if (msg == null || msg.getContent() == null || msg.getContent().isEmpty()) {
                continue;
            }
            String content = msg.getContent();
            if (maxMessageChars > 0 && content.length() > maxMessageChars) {
                content = content.substring(0, maxMessageChars) + "…";
            }
            String roleName = "user".equals(msg.getRole()) ? "用户" : "助手";
            String line = roleName + "：" + content + "\n";
            if (used + line.length() > maxTotalChars) {
                if (kept.isEmpty()) {
                    kept.addFirst(line.substring(0, Math.min(line.length(), maxTotalChars)));
                }
                break;
            }
            kept.addFirst(line);
            used += line.length();
        }
        return String.join("", kept);
    }

    private static void recursiveSplit(String text, String[] separators, int sepIndex,
                                       int chunkSize, int overlap, List<String> chunks) {
        if (text.length() <= chunkSize) {
            chunks.add(text.trim());
            return;
        }

        if (sepIndex >= separators.length) {
            for (int i = 0; i < text.length(); i += chunkSize - overlap) {
                int end = Math.min(i + chunkSize, text.length());
                chunks.add(text.substring(i, end).trim());
            }
            return;
        }

        String separator = separators[sepIndex];
        String[] parts = text.split(java.util.regex.Pattern.quote(separator), -1);

        StringBuilder current = new StringBuilder();
        for (String part : parts) {
            if (current.length() + part.length() + separator.length() > chunkSize) {
                if (current.length() > 0) {
                    chunks.add(current.toString().trim());
                    current = new StringBuilder();
                }
                if (part.length() > chunkSize) {
                    recursiveSplit(part, separators, sepIndex + 1, chunkSize, overlap, chunks);
                } else {
                    current.append(part).append(separator);
                }
            } else {
                current.append(part).append(separator);
            }
        }

        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
    }
}
