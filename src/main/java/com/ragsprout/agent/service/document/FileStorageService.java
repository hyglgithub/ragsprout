package com.ragsprout.agent.service.document;

import com.ragsprout.agent.config.FileStorageConfig;
import com.ragsprout.agent.exception.RagException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDate;

@Slf4j
@Service
public class FileStorageService {

    private final Path storageRoot;

    public FileStorageService(FileStorageConfig config) {
        this.storageRoot = Paths.get(config.getPath()).toAbsolutePath();
        try {
            Files.createDirectories(storageRoot);
        } catch (IOException e) {
            throw new RagException("Failed to create storage directory: " + storageRoot, e.getMessage());
        }
    }

    public String store(String docId, String fileName, byte[] content) {
        try {
            LocalDate today = LocalDate.now();
            String datePath = String.format("%d/%02d/%02d", today.getYear(), today.getMonthValue(), today.getDayOfMonth());
            Path dateDir = storageRoot.resolve(datePath);
            Files.createDirectories(dateDir);
            // 按 docId 加前缀，避免同名文件在同一天互相覆盖
            String safeName = Paths.get(fileName == null ? "file" : fileName).getFileName().toString();
            String storedName = docId + "-" + safeName;
            Path filePath = dateDir.resolve(storedName);
            Files.write(filePath, content, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            log.info("Stored file: {}", filePath);
            return datePath + "/" + storedName;
        } catch (IOException e) {
            throw new RagException("Failed to store file for docId: " + docId, e.getMessage());
        }
    }

    /** 读取原始文件内容（复制文档时使用） */
    public byte[] readBytes(String filePath) {
        try {
            Path fullPath = storageRoot.resolve(filePath);
            return Files.readAllBytes(fullPath);
        } catch (IOException e) {
            throw new RagException("Failed to read stored file: " + filePath, e.getMessage());
        }
    }

    public Resource load(String filePath) {
        Path fullPath = storageRoot.resolve(filePath);
        if (!Files.exists(fullPath)) {
            throw new RagException.DocumentParseException("File not found: " + fullPath);
        }
        return new FileSystemResource(fullPath);
    }

    public void delete(String filePath) {
        try {
            Path fullPath = storageRoot.resolve(filePath);
            if (Files.exists(fullPath)) {
                Files.delete(fullPath);
                log.info("Deleted file: {}", fullPath);
            }
        } catch (IOException e) {
            log.warn("Failed to delete file: {}", filePath, e);
        }
    }
}
