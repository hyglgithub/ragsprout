package com.ragsprout.agent.service.document;

import com.ragsprout.agent.config.FileStorageProperties;
import com.ragsprout.agent.common.exception.RagException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.regex.Pattern;

@Slf4j
@Service
public class FileStorageService {

    private static final Pattern SAFE_EXTENSION = Pattern.compile("[A-Za-z0-9]{1,16}");

    private final Path storageRoot;

    public FileStorageService(FileStorageProperties config) {
        this.storageRoot = Paths.get(config.getPath()).toAbsolutePath();
        try {
            Files.createDirectories(storageRoot);
        } catch (IOException e) {
            throw new RagException("STORAGE_ERROR", "无法创建文件存储目录", e);
        }
    }

    public String store(String docId, String fileName, byte[] content) {
        try {
            LocalDate today = LocalDate.now();
            String datePath = String.format("%d/%02d/%02d", today.getYear(), today.getMonthValue(), today.getDayOfMonth());
            Path dateDir = storageRoot.resolve(datePath);
            Files.createDirectories(dateDir);
            // 存储名只用 docId + 安全扩展名：与用户文件名长度/非法字符无关，避免超长路径或路径注入
            String storedName = docId + safeExtension(fileName);
            Path filePath = resolveInsideRoot(datePath + "/" + storedName);
            Files.write(filePath, content, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            log.info("Stored file: {}", filePath);
            return datePath + "/" + storedName;
        } catch (RagException e) {
            throw e;
        } catch (IOException e) {
            throw new RagException("STORAGE_ERROR", "保存文件失败", e);
        }
    }

    /** 读取原始文件内容（复制文档时使用） */
    public byte[] readBytes(String filePath) {
        Path fullPath = resolveInsideRoot(filePath);
        try {
            return Files.readAllBytes(fullPath);
        } catch (IOException e) {
            throw new RagException("FILE_READ_ERROR", "原文档文件不存在或无法读取", e);
        }
    }

    public Resource load(String filePath) {
        Path fullPath = resolveInsideRoot(filePath);
        if (!Files.exists(fullPath)) {
            throw new RagException("FILE_NOT_FOUND", "原文档文件不存在");
        }
        return new FileSystemResource(fullPath);
    }

    public void delete(String filePath) {
        try {
            Path fullPath = storageRoot.resolve(filePath).normalize();
            if (fullPath.startsWith(storageRoot) && Files.exists(fullPath)) {
                Files.delete(fullPath);
                log.info("Deleted file: {}", fullPath);
            }
        } catch (IOException e) {
            log.warn("Failed to delete file: {}", filePath, e);
        }
    }

    private Path resolveInsideRoot(String relativePath) {
        Path fullPath = storageRoot.resolve(relativePath).normalize();
        if (!fullPath.startsWith(storageRoot)) {
            throw new RagException("FILE_NOT_FOUND", "原文档文件不存在");
        }
        return fullPath;
    }

    private static String safeExtension(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        String ext = fileName.substring(dot + 1);
        return SAFE_EXTENSION.matcher(ext).matches() ? "." + ext : "";
    }
}
