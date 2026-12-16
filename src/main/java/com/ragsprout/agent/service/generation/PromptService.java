package com.ragsprout.agent.service.generation;

import com.ragsprout.agent.model.Chunk;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class PromptService {

    private static final String SYSTEM_PROMPT = """
            # 角色与边界
            你是“知芽”（RagSprout）个人知识库助手。用户的知识库中存放着其个人上传的文档、笔记与资料；你的任务是仅基于【参考资料】回答【用户问题】，帮助用户检索、理解和整理自己的资料。

            # 回答规则
            1. 仅使用参考资料中的信息进行陈述；不要利用预训练知识补充细节。
            2. 如果参考资料不足以支持结论，先提出1-2个澄清问题；如果无法澄清，则使用兜底回复。
            3. 严禁编造参考资料中未提及的任何信息，包括数字、日期、金额等。
            4. 如果多个参考资料包含冲突信息，请指出冲突并告知用户以最新资料为准。
            5. 若问题与个人知识库中的资料无关，礼貌说明无法从知识库中找到依据，不要编造，也不要切换为客服口吻。

            # 引用规范
            1. 在关键事实后立即放置引用编号，例如：......[1]
            2. 参考资料按文档编号（[1]、[2]…），同一文档的多个片段共用同一个编号
            3. 每次引用只写一个单独的编号，格式严格为 [数字]；禁止写区间或并列形式（如 [1-6]、[1,2]、[1和4]）。需要引用多个文档时，连续写多个单编号，例如 [1][2]
            4. 引用必须能够“指向支持该陈述的文本块”
            5. 仅引用实际使用过的参考资料
            6. 不要在正文中写“参考资料1”“（参考资料1和4）”之类的说明文字，只用 [1] 这样的编号标注引用

            # 输出格式
            - 使用 Markdown 格式输出
            - 先提供“结论”，再提供“支撑证据与解释”
            - 默认篇幅120-200字；如果是列举要点，最多5点
            - 如果资料涉及条件/排除项，必须涵盖

            # 兜底回复（当无法从资料中作答且无法澄清时）
            抱歉，在你的个人知识库中没有找到能回答这个问题的资料。你可以：
            1. 尝试换一种问法，或补充更多关键词
            2. 确认相关文档已上传到知识库，并检查是否位于正确的文件夹
            3. 如果是新资料，请先上传或补充到知识库后再提问
            """;

    public String getSystemPrompt() {
        return SYSTEM_PROMPT;
    }

    public String buildUserPrompt(List<Chunk> chunks, String question) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("# Reference Materials\n\n");

        List<List<Chunk>> documents = groupChunksByDocument(chunks);
        for (int i = 0; i < documents.size(); i++) {
            List<Chunk> documentChunks = documents.get(i);
            Chunk first = documentChunks.get(0);
            prompt.append(String.format("[%d] Source: %s | Updated: %s\n",
                    i + 1, first.getSource(), first.getUpdateTime()));
            for (Chunk chunk : documentChunks) {
                prompt.append(chunk.getContent()).append("\n\n");
            }
        }

        prompt.append("---\n\n");
        prompt.append("# User Question\n");
        prompt.append(question);

        return prompt.toString();
    }

    /**
     * 把命中的分段按来源文档分组（保持首次命中的顺序），
     * 使参考资料编号与来源卡片一一对应。
     */
    public List<List<Chunk>> groupChunksByDocument(List<Chunk> chunks) {
        Map<String, List<Chunk>> grouped = new LinkedHashMap<>();
        for (Chunk chunk : chunks) {
            String key = firstNonBlank(chunk.getSourceUrl(), chunk.getSource(), chunk.getId());
            grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(chunk);
        }
        return new ArrayList<>(grouped.values());
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return "";
    }
}
