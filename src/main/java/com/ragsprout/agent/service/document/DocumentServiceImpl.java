package com.ragsprout.agent.service.document;

import com.ragsprout.agent.config.OcrProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.ParseResult;
import com.ragsprout.agent.common.util.TextUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.tika.Tika;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.Parser;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import org.xml.sax.SAXException;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

@Slf4j
@Service
public class DocumentServiceImpl implements DocumentService {

    private static final int MAX_TEXT_LENGTH = 10 * 1024 * 1024; // 10MB

    private final Tika tika = new Tika();
    private final Parser parser = new AutoDetectParser();
    private final StructuredDocumentParser structuredParser;
    private final PdfDocumentParser pdfParser;
    private final ImageRecognitionService imageRecognitionService;

    @Autowired
    public DocumentServiceImpl(ImageRecognitionService imageRecognitionService, OcrService ocrService,
                               OcrProperties ocrConfig) {
        this.imageRecognitionService = imageRecognitionService;
        this.structuredParser = new StructuredDocumentParser(ocrService);
        this.pdfParser = ocrService != null && ocrConfig != null
                ? new PdfDocumentParser(ocrService, ocrConfig) : null;
    }

    public DocumentServiceImpl(ImageRecognitionService imageRecognitionService) {
        this.imageRecognitionService = imageRecognitionService;
        this.structuredParser = new StructuredDocumentParser();
        this.pdfParser = null;
    }

    /** 单元测试或无 Spring 场景：不启用图片识别与 OCR，图片交由 Tika 处理 */
    public DocumentServiceImpl() {
        this(null);
    }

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

        // PDF：按页提取文本层，扫描页/乱码页走 OCR；失败时返回明确原因（不再回退 Tika）
        if (pdfParser != null && isPdf(fileName, content)) {
            return pdfParser.parse(fileName, content);
        }

        if (imageRecognitionService != null && ImageRecognitionService.detectMime(fileName, content) != null) {
            return parseImage(fileName, content);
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

    /** 图片文档：用多模态模型生成描述 + OCR 文本，作为可检索内容 */
    private ParseResult parseImage(String fileName, byte[] content) {
        try {
            ImageRecognitionService.ImageDescription description =
                    imageRecognitionService.describe(content, fileName);
            if (description == null || description.text() == null || description.text().isBlank()) {
                return ParseResult.failure("图片内容识别结果为空");
            }
            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("parser", "image");
            if (description.title() != null && !description.title().isBlank()) {
                metadata.put("suggestedTitle", description.title());
            }
            return ParseResult.success("text/plain", description.text(), metadata);
        } catch (Exception e) {
            log.warn("Image recognition failed for {}: {}", fileName, e.getMessage());
            String message = e.getMessage();
            String reason;
            if (e instanceof RagException && message != null && !message.isBlank()
                    && !message.contains("HTTP") && !message.contains("Vision API")) {
                reason = message;
            } else {
                reason = "图片识别服务暂不可用，请稍后重试";
            }
            if (!reason.contains("图片")) {
                reason = "图片内容识别失败：" + reason;
            }
            return ParseResult.failure(reason);
        }
    }

    private static boolean isPdf(String fileName, byte[] content) {
        if (fileName != null && fileName.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")) {
            return true;
        }
        return content.length >= 5 && content[0] == '%' && content[1] == 'P' && content[2] == 'D'
                && content[3] == 'F' && content[4] == '-';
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
