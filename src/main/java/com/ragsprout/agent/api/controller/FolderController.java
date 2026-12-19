package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.service.knowledge.KnowledgeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/folders")
@RequiredArgsConstructor
@Tag(name = "Folders", description = "Knowledge base folder management")
public class FolderController {

    private final KnowledgeService knowledgeService;

    @GetMapping
    @Operation(summary = "List knowledge base folders")
    public ResponseEntity<Map<String, Object>> listFolders() {
        return ResponseEntity.ok(Map.of("folders", knowledgeService.listFolders()));
    }

    @PostMapping
    @Operation(summary = "Create a folder")
    public ResponseEntity<Map<String, Object>> createFolder(@RequestBody Map<String, Object> body) {
        Object name = body.get("name");
        return ResponseEntity.ok(knowledgeService.createFolder(name == null ? null : name.toString()));
    }

    @PatchMapping("/{folderId}")
    @Operation(summary = "Rename or reorder a folder")
    public ResponseEntity<Map<String, Object>> updateFolder(
            @PathVariable String folderId,
            @RequestBody Map<String, Object> body) {
        String name = body.get("name") == null ? null : body.get("name").toString();
        Integer position = body.get("position") instanceof Number n ? n.intValue() : null;
        return ResponseEntity.ok(knowledgeService.updateFolder(folderId, name, position));
    }

    @DeleteMapping("/{folderId}")
    @Operation(summary = "Delete a folder and all documents inside it")
    public ResponseEntity<Map<String, Object>> deleteFolder(@PathVariable String folderId) {
        return ResponseEntity.ok(knowledgeService.deleteFolder(folderId));
    }
}
