package com.ragsprout.agent.service.document;

import com.ragsprout.agent.config.FileStorageProperties;
import com.ragsprout.agent.common.exception.RagException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FileStorageServiceTest {

    @TempDir
    Path tempDir;

    private FileStorageService service;

    @BeforeEach
    void setUp() {
        FileStorageProperties config = new FileStorageProperties();
        config.setPath(tempDir.toString());
        service = new FileStorageService(config);
    }

    @Test
    void storeUsesDocIdBasedNameSoLongFileNamesStillWork() {
        String longName = "汉".repeat(150) + ".md"; // would exceed Windows path limits if used verbatim

        String storedPath = service.store("doc-123", longName, "内容".getBytes(StandardCharsets.UTF_8));

        assertTrue(storedPath.endsWith("/doc-123.md"), "unexpected stored path: " + storedPath);
        byte[] read = service.readBytes(storedPath);
        assertEquals("内容", new String(read, StandardCharsets.UTF_8));
        assertArrayEquals("内容".getBytes(StandardCharsets.UTF_8), read);
    }

    @Test
    void storeHandlesHostileFileNameCharacters() {
        String storedPath = service.store("doc-456", "bad:name?*<>|.md", new byte[]{1, 2, 3});

        assertTrue(storedPath.endsWith("/doc-456.md"), "unexpected stored path: " + storedPath);
        assertArrayEquals(new byte[]{1, 2, 3}, service.readBytes(storedPath));
    }

    @Test
    void storeOmitsInvalidExtension() {
        String storedPath = service.store("doc-789", "noext:file", new byte[]{1});

        assertTrue(storedPath.endsWith("/doc-789"), "unexpected stored path: " + storedPath);
    }

    @Test
    void loadMissingFileReportsNotFoundWithoutLeakingAbsolutePath() {
        RagException ex = assertThrows(RagException.class, () -> service.load("2026/12/17/missing.md"));

        assertEquals("FILE_NOT_FOUND", ex.getErrorCode());
        assertFalse(ex.getErrorMessage().contains(tempDir.toString()),
                "error message must not expose server paths: " + ex.getErrorMessage());
    }

    @Test
    void readBytesMissingFileDoesNotLeakAbsolutePath() {
        RagException ex = assertThrows(RagException.class,
                () -> service.readBytes("2026/12/17/missing.md"));

        assertEquals("FILE_READ_ERROR", ex.getErrorCode());
        assertFalse(ex.getMessage().contains(tempDir.toString()),
                "error message must not expose server paths: " + ex.getMessage());
    }

    @Test
    void readBytesRejectsPathTraversalOutsideStorageRoot() {
        assertThrows(RagException.class, () -> service.readBytes("../outside.txt"));
        assertThrows(RagException.class, () -> service.load("../outside.txt"));
    }
}
