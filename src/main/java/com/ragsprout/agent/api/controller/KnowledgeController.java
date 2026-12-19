package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.service.knowledge.KnowledgeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/knowledge")
@RequiredArgsConstructor
@Tag(name = "Knowledge", description = "Knowledge base tree")
public class KnowledgeController {

    private final KnowledgeService knowledgeService;

    @GetMapping("/tree")
    @Operation(summary = "Get the knowledge base folder/document tree")
    public ResponseEntity<Map<String, Object>> tree() {
        return ResponseEntity.ok(knowledgeService.tree());
    }
}
