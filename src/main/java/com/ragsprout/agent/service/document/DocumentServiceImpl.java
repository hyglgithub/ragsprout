package com.ragsprout.agent.service.document;

import com.ragsprout.agent.exception.RagException;
import com.ragsprout.agent.model.ParseResult;
import com.ragsprout.agent.util.TextUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.xml.sax.SAXException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

@Slf4j
@Service
public class DocumentServiceImpl implements DocumentService {

    private static final int MAX_TEXT_LENGTH = 10 * 1024 * 1024; // 10MB

    private final Tika tika = new Tika();
    private final Parser parser = new AutoDetectParser();
    private final StructuredDocumentParser structuredParser = new StructuredDocumentParser();

    @Override
    public ParseResult parseFile(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            return ParseResult.failure("File is empty");
        }
        try {
            return parseDocument(file.getOriginalFilename(), file.getBytes());
        } catch (IOException e) {
            log.error("Failed to read file: {}", file.getOriginalFilename(), e);
            return ParseResult.failure("Failed to read file: " + e.getMessage());
        }
    }

    @Override
    public ParseResult parseDocument(String fileName, byte[] content) {
        if (content == null || content.length == 0) {
            return ParseResult.failure("File is empty");
        }

        log.info("Parsing file: {}, size: {} bytes", fileName, content.length);

        ParseResult structured = structuredParser.parse(fileName, content);
        if (structured != null) {
            return structured;
        }

        try {
            String mimeType = "unknown";
            try {
                mimeType = tika.detect(content, fileName);
            } catch (Throwable t) {
                log.warn("MIME detection failed for {}: {}", fileName, t.getMessage());
            }

            BodyContentHandler handler = new BodyContentHandler(MAX_TEXT_LENGTH);
            Metadata metadata = new Metadata();
            metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, fileName);
            ParseContext context = new ParseContext();

            try (InputStream parseStream = new java.io.ByteArrayInputStream(content)) {
                parser.parse(parseStream, handler, metadata, context);
            }

            String text = TextUtil.cleanText(handler.toString());
            Map<String, String> metadataMap = extractMetadata(metadata);

            if (text.isEmpty()) {
                log.warn("File {} parsed to empty content", fileName);
                return ParseResult.failure("Parsed content is empty");
            }

            log.info("File {} parsed successfully, content length: {}", fileName, text.length());
            return ParseResult.success(mimeType, text, metadataMap);

        } catch (IOException e) {
            log.error("Failed to read file: {}", fileName, e);
            return ParseResult.failure("Failed to read file: " + e.getMessage());
        } catch (SAXException e) {
            log.error("Failed to parse document structure: {}", fileName, e);
            return ParseResult.failure("Document structure parse failed: " + e.getMessage());
        } catch (Exception e) {
            log.error("Unexpected error parsing file: {}", fileName, e);
            return ParseResult.failure("Unexpected error: " + e.getMessage());
        }
    }

    @Override
    public String detectMimeType(MultipartFile file) {
        try (InputStream inputStream = file.getInputStream()) {
            return tika.detect(inputStream, file.getOriginalFilename());
        } catch (IOException e) {
            throw new RagException.DocumentParseException("Failed to detect MIME type", e);
        }
    }

    private Map<String, String> extractMetadata(Metadata metadata) {
        Map<String, String> result = new HashMap<>();
        for (String name : metadata.names()) {
            String value = metadata.get(name);
            if (value != null && !value.isEmpty()) {
                result.put(name, value);
            }
        }
        return result;
    }
}
