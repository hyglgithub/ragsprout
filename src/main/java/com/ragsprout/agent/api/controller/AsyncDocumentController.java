package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.service.document.AsyncDocumentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import com.ragsprout.agent.common.exception.RagException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
@Tag(name = "Documents", description = "Knowledge base document management")
public class AsyncDocumentController {

    private final AsyncDocumentService asyncDocumentService;

    @PostMapping("/upload-async")
    @Operation(summary = "Upload a document and process it in the background")
    public ResponseEntity<Map<String, Object>> uploadAsync(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "source", required = false) String source,
            @RequestParam(value = "folderId", required = false) String folderId) {
        return ResponseEntity.ok(asyncDocumentService.submitUpload(file, source, folderId));
    }

    @PostMapping("/{docId}/reindex-async")
    @Operation(summary = "Re-parse, chunk and embed a stored document in the background")
    public ResponseEntity<Map<String, Object>> reindexAsync(@PathVariable String docId) {
        return ResponseEntity.ok(asyncDocumentService.submitReindex(docId));
    }

    @PostMapping("/batch-reindex")
    @Operation(summary = "Start background re-index for multiple documents")
    public ResponseEntity<Map<String, Object>> batchReindex(@RequestBody Map<String, Object> body) {
        List<String> docIds = parseIds(body.get("docIds"));
        List<String> started = new ArrayList<>();
        List<Map<String, String>> skipped = new ArrayList<>();
        for (String docId : docIds) {
            try {
                asyncDocumentService.submitReindex(docId);
                started.add(docId);
            } catch (RagException e) {
                Map<String, String> item = new LinkedHashMap<>();
                item.put("id", docId);
                item.put("reason", e.getErrorMessage());
                skipped.add(item);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("started", started);
        result.put("skipped", skipped);
        result.put("status", skipped.isEmpty() ? "ok" : (started.isEmpty() ? "failed" : "partial"));
        return ResponseEntity.ok(result);
    }

    @SuppressWarnings("unchecked")
    private static List<String> parseIds(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (Object item : list) {
            if (item != null && !String.valueOf(item).isBlank()) {
                ids.add(String.valueOf(item));
            }
        }
        return new ArrayList<>(ids);
    }

    @GetMapping("/{docId}/status")
    @Operation(summary = "Get async processing status for a document")
    public ResponseEntity<Map<String, Object>> status(@PathVariable String docId) {
        return ResponseEntity.ok(asyncDocumentService.status(docId));
    }
}
