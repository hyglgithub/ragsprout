package com.ragsprout.agent.service.document;

import com.ragsprout.agent.config.OcrProperties;
import com.ragsprout.agent.domain.ParseResult;
import com.ragsprout.agent.common.util.TextUtil;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * PDF 解析：按页提取文本层；对无文本层（扫描页）、文本过短或字体编码损坏（乱码）的页面，
 * 渲染为图片后走 OCR（本地为主 + 视觉模型兜底）。混合型 PDF 逐页选择文本或 OCR 结果。
 */
@Slf4j
class PdfDocumentParser {

    private static final int MAX_RENDER_DIMENSION = 2400;
    private static final int MIN_USABLE_CHARS = 10;
    private static final Pattern GENERIC_TITLE = Pattern.compile(
            "^(untitled|无标题|未命名|microsoft (word|powerpoint)|presentation\\s*\\d*|slide\\s*\\d*|document\\s*\\d*)$",
            Pattern.CASE_INSENSITIVE);

    private final OcrService ocrService;
    private final OcrProperties config;

    PdfDocumentParser(OcrService ocrService, OcrProperties config) {
        this.ocrService = ocrService;
        this.config = config;
    }

    ParseResult parse(String fileName, byte[] content) {
        PDDocument doc = null;
        try {
            doc = Loader.loadPDF(content);
            int totalPages = doc.getNumberOfPages();
            if (totalPages <= 0) {
                return ParseResult.failure("PDF 中没有页面");
            }
            int maxPages = Math.max(1, config.getMaxPages());
            int pagesToProcess = Math.min(totalPages, maxPages);
            boolean truncated = totalPages > maxPages;

            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            PDFRenderer renderer = null;

            List<String> pageTexts = new ArrayList<>(Collections.nCopies(pagesToProcess, ""));
            List<Integer> ocrPageIndexes = new ArrayList<>();
            List<byte[]> ocrImages = new ArrayList<>();
            int textPages = 0;

            for (int i = 0; i < pagesToProcess; i++) {
                String raw = "";
                try {
                    stripper.setStartPage(i + 1);
                    stripper.setEndPage(i + 1);
                    raw = stripper.getText(doc);
                } catch (Exception e) {
                    log.debug("PDF text extraction failed on page {} of {}: {}", i + 1, fileName, e.getMessage());
                }
                String cleaned = TextUtil.cleanText(raw);
                if (isUsableText(cleaned)) {
                    pageTexts.set(i, cleaned);
                    textPages++;
                    continue;
                }
                // 无文本层 / 文本被截断极少 / 字体编码损坏：渲染为图片做 OCR
                if (config.isEnabled() && ocrService != null) {
                    try {
                        if (renderer == null) {
                            renderer = new PDFRenderer(doc);
                        }
                        byte[] image = renderPage(renderer, i);
                        if (image != null) {
                            ocrPageIndexes.add(i);
                            ocrImages.add(image);
                            continue;
                        }
                    } catch (Exception e) {
                        log.warn("PDF page render failed on page {} of {}: {}", i + 1, fileName, e.getMessage());
                    }
                }
                if (!cleaned.isEmpty()) {
                    pageTexts.set(i, cleaned);
                }
            }

            int ocrPages = 0;
            int visionPages = 0;
            int failedOcrPages = 0;
            if (!ocrImages.isEmpty()) {
                List<OcrService.OcrResult> results = ocrService.recognizeBatch(ocrImages, config.getMaxVisionPages());
                for (int k = 0; k < results.size(); k++) {
                    OcrService.OcrResult result = results.get(k);
                    String text = TextUtil.cleanText(result.text());
                    if (!text.isEmpty()) {
                        pageTexts.set(ocrPageIndexes.get(k), text);
                        ocrPages++;
                        if (result.visionUsed()) {
                            visionPages++;
                        }
                    } else {
                        failedOcrPages++;
                    }
                }
            }

            List<String> nonEmpty = new ArrayList<>();
            for (String text : pageTexts) {
                if (text != null && !text.isBlank()) {
                    nonEmpty.add(text.trim());
                }
            }
            if (nonEmpty.isEmpty()) {
                if (!ocrImages.isEmpty()) {
                    return ParseResult.failure("PDF 中没有可提取的文本（OCR 未识别到内容，失败页数 " + failedOcrPages + "）");
                }
                return ParseResult.failure("PDF 中没有可提取的文本");
            }

            String joined = String.join("\n\n", nonEmpty);
            int maxChars = Math.max(10_000, config.getMaxChars());
            if (joined.length() > maxChars) {
                joined = joined.substring(0, maxChars);
                truncated = true;
            }
            if (!ocrImages.isEmpty() && ocrPages < ocrImages.size() && failedOcrPages > 0) {
                joined += "\n\n*（有 " + failedOcrPages + " 页未能识别出文字）*";
            }
            if (truncated) {
                joined += "\n\n*（文档内容过长，已截断，仅索引前面的部分内容）*";
            }

            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("parser", "pdf");
            metadata.put("pdfPages", String.valueOf(totalPages));
            metadata.put("textPages", String.valueOf(textPages));
            metadata.put("ocrPages", String.valueOf(ocrPages));
            metadata.put("visionOcrPages", String.valueOf(visionPages));
            String title = pickTitle(doc, nonEmpty);
            if (title != null) {
                metadata.put("suggestedTitle", title);
            }
            log.info("PDF parsed {}: pages={} textPages={} ocrPages={} visionOcrPages={} chars={}",
                    fileName, totalPages, textPages, ocrPages, visionPages, joined.length());
            return ParseResult.success("text/plain", joined.trim(), metadata);
        } catch (InvalidPasswordException e) {
            return ParseResult.failure("PDF 文件已加密，无法解析内容");
        } catch (Exception e) {
            log.warn("PDF parsing failed for {}: {}", fileName, e.getMessage());
            return ParseResult.failure("PDF 文件损坏或无法解析：" + safeMessage(e));
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Exception ignored) {
                    // ignore close failure
                }
            }
        }
    }

    /** 有足够文本且不是控制字符/私用区乱码的页面才直接使用文本层 */
    static boolean isUsableText(String text) {
        if (text == null) {
            return false;
        }
        int total = 0;
        int bad = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isWhitespace(c)) {
                continue;
            }
            total++;
            if (c == '\uFFFD' || Character.isISOControl(c) || Character.getType(c) == Character.PRIVATE_USE
                    || c == '\uFFFE' || c == '\uFFFF') {
                bad++;
            }
        }
        if (total < MIN_USABLE_CHARS) {
            return false;
        }
        return bad <= 2 && bad * 50 <= total;
    }

    private byte[] renderPage(PDFRenderer renderer, int pageIndex) {
        try {
            int dpi = Math.max(72, config.getRenderDpi());
            BufferedImage image = renderer.renderImageWithDPI(pageIndex, dpi, ImageType.RGB);
            BufferedImage target = scaleDown(image, MAX_RENDER_DIMENSION);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(target, "png", out)) {
                return null;
            }
            return out.toByteArray();
        } catch (Exception e) {
            log.warn("Failed to render PDF page {}: {}", pageIndex + 1, e.getMessage());
            return null;
        }
    }

    private static BufferedImage scaleDown(BufferedImage source, int maxDimension) {
        int width = source.getWidth();
        int height = source.getHeight();
        int longest = Math.max(width, height);
        if (longest <= maxDimension) {
            return source;
        }
        double ratio = (double) maxDimension / longest;
        int targetWidth = Math.max(1, (int) Math.round(width * ratio));
        int targetHeight = Math.max(1, (int) Math.round(height * ratio));
        BufferedImage scaled = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        g.dispose();
        return scaled;
    }

    private static String pickTitle(PDDocument doc, List<String> pages) {
        String meta = null;
        try {
            meta = doc.getDocumentInformation() != null ? doc.getDocumentInformation().getTitle() : null;
        } catch (Exception ignored) {
            // metadata unavailable
        }
        String cleaned = meaningfulTitle(meta);
        if (cleaned != null) {
            return cleaned;
        }
        if (!pages.isEmpty()) {
            String[] lines = pages.get(0).split("\n");
            int scanned = 0;
            for (String line : lines) {
                if (scanned++ > 10) {
                    break;
                }
                String candidate = line.trim()
                        .replaceAll("^[#>*\\-\\s]+", "")
                        .replaceAll("\\s+", " ")
                        .trim();
                if (candidate.length() >= 4 && candidate.length() <= 60
                        && !candidate.matches("[\\d\\s./%:：\\-]+")
                        && candidate.codePoints().anyMatch(cp -> Character.isLetterOrDigit(cp))) {
                    return candidate;
                }
            }
        }
        return null;
    }

    private static String meaningfulTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String title = raw.replaceAll("\\s+", " ").trim();
        if (title.length() < 2 || title.length() > 60 || GENERIC_TITLE.matcher(title).matches()) {
            return null;
        }
        if (title.codePoints().noneMatch(cp -> Character.isLetterOrDigit(cp))) {
            return null;
        }
        return title;
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 120 ? message.substring(0, 120) : message;
    }
}
