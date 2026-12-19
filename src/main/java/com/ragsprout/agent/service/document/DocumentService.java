package com.ragsprout.agent.service.document;

import com.ragsprout.agent.domain.ParseResult;
import org.springframework.web.multipart.MultipartFile;

public interface DocumentService {
    ParseResult parseFile(MultipartFile file);
    /** 按文件名与原始字节解析文档（重新索引时使用已存储的文件） */
    ParseResult parseDocument(String fileName, byte[] content);
    String detectMimeType(MultipartFile file);
}
