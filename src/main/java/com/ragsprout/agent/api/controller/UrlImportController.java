package com.ragsprout.agent.api.controller;

import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.service.document.UrlImportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 网页链接导入接口：单篇 URL 正文提取 → 知识库文档。
 */
@Slf4j
@RestController
@RequestMapping("/api/documents")
@RequiredArgsConstructor
@Tag(name = "Documents", description = "Knowledge base document management")
public class UrlImportController {

    private final UrlImportService urlImportService;

    @PostMapping("/import-url")
    @Operation(summary = "Import a web article as a knowledge-base document")
    public ResponseEntity<Map<String, Object>> importUrl(@RequestBody Map<String, Object> body) {
        Object urlObj = body != null ? body.get("url") : null;
        if (urlObj == null || String.valueOf(urlObj).isBlank()) {
            throw new RagException("INVALID_URL", "请输入网页链接");
        }
        Object folderObj = body.get("folderId");
        String folderId = folderObj == null || String.valueOf(folderObj).isBlank()
                ? null : String.valueOf(folderObj);
        return ResponseEntity.ok(urlImportService.importUrl(String.valueOf(urlObj), folderId));
    }
}
