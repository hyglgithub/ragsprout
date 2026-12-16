package com.ragsprout.agent.service.generation;

import com.ragsprout.agent.model.Chunk;
import com.ragsprout.agent.model.RagResponse;

import java.util.List;

public interface LlmService {
    String generate(String systemPrompt, String userMessage);
    RagResponse generateWithCitations(List<Chunk> chunks, String question);
}
