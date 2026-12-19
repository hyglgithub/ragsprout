package com.ragsprout.agent.service.document;

import com.ragsprout.agent.domain.ParseResult;
import lombok.extern.slf4j.Slf4j;
import org.apache.poi.EncryptedDocumentException;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.FormulaEvaluator;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFGroupShape;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTableRow;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.apache.poi.xwpf.usermodel.IBodyElement;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.apache.poi.xwpf.usermodel.XWPFParagraph;
import org.apache.poi.xwpf.usermodel.XWPFStyle;
import org.apache.poi.xwpf.usermodel.XWPFStyles;
import org.apache.poi.xwpf.usermodel.XWPFTable;
import org.apache.poi.xwpf.usermodel.XWPFTableCell;
import org.apache.poi.xwpf.usermodel.XWPFTableRow;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 结构化文档解析：把表格（xlsx/xls/csv/tsv）、Word（docx）与演示文稿（pptx）转换为带标题层级的 Markdown，
 * 让表格切片保留表头、标题参与 Markdown 层级切片；图片型幻灯片经 OCR 转为可检索文本。
 * 未识别的格式返回 null 交由 Tika。
 */
@Slf4j
public class StructuredDocumentParser {

    /** 单个工作表/CSV 最多读取的非空行数 */
    static final int MAX_ROWS = 2000;
    /** 单个表格最多索引的列数 */
    static final int MAX_COLUMNS = 100;
    /** 一次解析输出的最大字符数（防止超大表格产生天量切片） */
    static final int MAX_TOTAL_CHARS = 600_000;
    static final int MAX_DOCX_CHARS = 1_000_000;
    static final int MAX_PPTX_CHARS = 1_000_000;

    private final OcrService ocrService;

    public StructuredDocumentParser() {
        this(null);
    }

    public StructuredDocumentParser(OcrService ocrService) {
        this.ocrService = ocrService;
    }

    private static final Pattern DEFAULT_SHEET_NAME = Pattern.compile("^(sheet|工作表|表)\\s*\\d*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEADING_STYLE = Pattern.compile("^(?:heading|标题)\\s*([1-6一二三四五六])$");
    private static final Pattern NUMERIC_LIKE = Pattern.compile(
            "^[+-]?[¥￥$€]?\\s*[\\d,]+(?:\\.\\d+)?\\s*(?:%|万|亿|元|美元)?$" +
                    "|^\\d{1,4}[-/年.]\\d{1,2}(?:[-/月.]\\d{1,2}日?)?$");

    /**
     * 解析支持的结构化文档。返回 null 表示该格式不在此解析器处理范围内。
     */
    public ParseResult parse(String fileName, byte[] content) {
        if (content == null || content.length == 0) {
            return null;
        }
        String ext = extensionOf(fileName);
        return switch (ext) {
            case "xlsx", "xlsm", "xltx", "xltm", "xls" -> parseSpreadsheet(fileName, content);
            case "csv", "tsv" -> parseDelimited(fileName, content, ext);
            case "docx", "docm", "dotx" -> parseDocx(fileName, content);
            case "pptx", "pptm", "potx", "potm", "ppsx", "ppsm" -> parsePptx(fileName, content);
            case "txt", "text", "md", "markdown", "log" -> parseLegacyText(fileName, content);
            default -> null;
        };
    }

    private static String extensionOf(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        if (dot < 0 || dot == fileName.length() - 1) {
            return "";
        }
        return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- spreadsheet

    private ParseResult parseSpreadsheet(String fileName, byte[] content) {
        try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(content))) {
            DataFormatter formatter = new DataFormatter();
            FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
            StringBuilder out = new StringBuilder();
            out.append("# ").append(headingText(fileName)).append("\n\n");
            String suggestedTitle = null;
            boolean truncated = false;
            boolean anyTable = false;
            int sheetCount = workbook.getNumberOfSheets();

            for (int s = 0; s < sheetCount; s++) {
                Sheet sheet = workbook.getSheetAt(s);
                if (sheet == null) {
                    continue;
                }
                String sheetName = headingText(sheet.getSheetName());
                if (sheetName.isEmpty()) {
                    sheetName = "工作表" + (s + 1);
                }
                SheetRows sheetRows = readSheetRows(sheet, formatter, evaluator);
                if (sheetRows.rows.isEmpty()) {
                    continue;
                }
                if (suggestedTitle == null && !isDefaultSheetName(sheetName)) {
                    suggestedTitle = trimTitle(sheetName);
                }
                int budget = MAX_TOTAL_CHARS - out.length() - 120;
                if (budget < 80) {
                    truncated = true;
                    break;
                }
                boolean[] tableTruncated = {false};
                String table = formatTable(sheetRows.rows, budget, tableTruncated, true);
                if (table.isEmpty()) {
                    continue;
                }
                anyTable = true;
                out.append("## ").append(sheetName).append("\n\n").append(table).append("\n\n");
                if (sheetRows.truncated || tableTruncated[0]) {
                    truncated = true;
                    break;
                }
            }

            if (!anyTable) {
                return ParseResult.failure("表格中没有可索引的数据");
            }
            if (truncated) {
                out.append("*（表格数据过多，已截断，仅索引前面的部分内容）*\n");
            }
            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("parser", "spreadsheet");
            if (suggestedTitle != null) {
                metadata.put("suggestedTitle", suggestedTitle);
            }
            return ParseResult.success("text/markdown", out.toString().trim(), metadata);
        } catch (EncryptedDocumentException e) {
            return ParseResult.failure("表格文件已加密，无法解析内容");
        } catch (Exception e) {
            log.warn("Structured spreadsheet parsing failed for {}, falling back: {}", fileName, e.getMessage());
            return null;
        }
    }

    private static final class SheetRows {
        final List<List<String>> rows;
        final boolean truncated;

        SheetRows(List<List<String>> rows, boolean truncated) {
            this.rows = rows;
            this.truncated = truncated;
        }
    }

    private SheetRows readSheetRows(Sheet sheet, DataFormatter formatter, FormulaEvaluator evaluator) {
        List<List<String>> rows = new ArrayList<>();
        boolean truncated = false;
        int firstRow = sheet.getFirstRowNum();
        int lastRow = sheet.getLastRowNum();
        for (int r = Math.max(0, firstRow); r <= lastRow; r++) {
            Row row = sheet.getRow(r);
            if (row == null) {
                continue;
            }
            short lastCell = row.getLastCellNum();
            if (lastCell <= 0) {
                continue;
            }
            List<String> cells = new ArrayList<>();
            boolean nonEmpty = false;
            for (int c = 0; c < lastCell; c++) {
                Cell cell = row.getCell(c, Row.MissingCellPolicy.RETURN_BLANK_AS_NULL);
                String value = "";
                if (cell != null) {
                    try {
                        value = formatter.formatCellValue(cell, evaluator);
                    } catch (Exception formulaError) {
                        try {
                            value = formatter.formatCellValue(cell);
                        } catch (Exception ignored) {
                            value = "";
                        }
                    }
                    value = escapeCell(value);
                }
                if (!value.isEmpty()) {
                    nonEmpty = true;
                }
                cells.add(value);
            }
            if (!nonEmpty) {
                continue;
            }
            rows.add(cells);
            if (rows.size() >= MAX_ROWS) {
                truncated = true;
                break;
            }
        }
        return new SheetRows(rows, truncated);
    }

    // ---------------------------------------------------------------- delimited text

    private ParseResult parseDelimited(String fileName, byte[] content, String ext) {
        String text = decodeText(content);
        if (!text.isEmpty() && text.charAt(0) == '﻿') {
            text = text.substring(1);
        }
        char delimiter = "tsv".equals(ext) ? '\t' : sniffDelimiter(text);
        List<List<String>> rows = parseDelimitedRows(text, delimiter);
        if (rows.isEmpty()) {
            return ParseResult.failure("文件内容为空");
        }
        boolean truncated = false;
        if (rows.size() > MAX_ROWS) {
            rows = new ArrayList<>(rows.subList(0, MAX_ROWS));
            truncated = true;
        }
        List<List<String>> normalized = new ArrayList<>(rows.size());
        int maxCols = 0;
        for (List<String> row : rows) {
            List<String> cells = new ArrayList<>(row.size());
            for (String cell : row) {
                cells.add(escapeCell(cell));
            }
            maxCols = Math.max(maxCols, cells.size());
            normalized.add(cells);
        }
        // 单列文件退化为普通文本，按段落/句子切片而不是表格
        if ("tsv".equals(ext) ? maxCols < 2 : maxCols <= 1) {
            String plain = TextUtilCompat.trimTrailing(text.replace("\r\n", "\n").replace('\r', '\n'));
            if (plain.isEmpty()) {
                return ParseResult.failure("文件内容为空");
            }
            return ParseResult.success("text/plain", plain, Map.of("parser", "text"));
        }

        StringBuilder out = new StringBuilder();
        out.append("# ").append(headingText(fileName)).append("\n\n");
        boolean[] tableTruncated = {false};
        String table = formatTable(normalized, MAX_TOTAL_CHARS - out.length() - 120, tableTruncated, true);
        if (table.isEmpty()) {
            return ParseResult.failure("文件内容为空");
        }
        out.append(table);
        if (truncated || tableTruncated[0]) {
            out.append("\n\n*（表格数据过多，已截断，仅索引前面的部分内容）*");
        }
        return ParseResult.success("text/markdown", out.toString().trim(), Map.of("parser", "delimited"));
    }

    private static char sniffDelimiter(String text) {
        int comma = 0, tab = 0, semicolon = 0;
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
            } else if (!inQuotes) {
                if (c == '\n' || c == '\r') {
                    break;
                }
                if (c == ',') comma++;
                else if (c == '\t') tab++;
                else if (c == ';') semicolon++;
            }
        }
        if (tab > comma && tab >= semicolon) return '\t';
        if (semicolon > comma && semicolon > tab) return ';';
        return ',';
    }

    private static List<List<String>> parseDelimitedRows(String text, char delimiter) {
        List<List<String>> rows = new ArrayList<>();
        List<String> row = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        boolean cellStarted = false;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < len && text.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cell.append(c);
                }
                continue;
            }
            if (c == '"' && !cellStarted) {
                inQuotes = true;
                cellStarted = true;
            } else if (c == delimiter) {
                row.add(cell.toString());
                cell.setLength(0);
                cellStarted = false;
            } else if (c == '\n' || c == '\r') {
                if (c == '\r' && i + 1 < len && text.charAt(i + 1) == '\n') {
                    i++;
                }
                row.add(cell.toString());
                cell.setLength(0);
                cellStarted = false;
                addDelimitedRow(rows, row);
                row = new ArrayList<>();
            } else {
                cell.append(c);
                cellStarted = true;
            }
        }
        if (cell.length() > 0 || !row.isEmpty()) {
            row.add(cell.toString());
            addDelimitedRow(rows, row);
        }
        return rows;
    }

    private static void addDelimitedRow(List<List<String>> rows, List<String> row) {
        for (String cell : row) {
            if (cell != null && !cell.trim().isEmpty()) {
                rows.add(row);
                return;
            }
        }
    }

    // ---------------------------------------------------------------- docx

    private ParseResult parseDocx(String fileName, byte[] content) {
        try (XWPFDocument doc = new XWPFDocument(new ByteArrayInputStream(content))) {
            XWPFStyles styles = doc.getStyles();
            StringBuilder out = new StringBuilder();
            String firstHeading = null;
            boolean truncated = false;
            int total = 0;

            for (IBodyElement element : doc.getBodyElements()) {
                if (element instanceof XWPFParagraph paragraph) {
                    String text = normalizeInline(paragraph.getText());
                    if (text.isEmpty()) {
                        continue;
                    }
                    int level = docxHeadingLevel(paragraph, styles);
                    String block;
                    if (level > 0) {
                        String heading = text.length() > 200 ? text.substring(0, 200) : text;
                        if (firstHeading == null) {
                            firstHeading = heading;
                        }
                        block = "#".repeat(Math.min(level, 4)) + " " + heading;
                    } else if (isListItem(paragraph, styles)) {
                        block = "- " + text;
                    } else {
                        block = text;
                    }
                    if (total + block.length() > MAX_DOCX_CHARS) {
                        truncated = true;
                        break;
                    }
                    out.append(block).append("\n\n");
                    total += block.length() + 2;
                } else if (element instanceof XWPFTable table) {
                    List<List<String>> rows = extractDocxTable(table);
                    if (rows.isEmpty()) {
                        continue;
                    }
                    if (total >= MAX_DOCX_CHARS) {
                        truncated = true;
                        break;
                    }
                    boolean[] tableTruncated = {false};
                    String tableMd = formatTable(rows, MAX_DOCX_CHARS - total - 120, tableTruncated, true);
                    if (!tableMd.isEmpty()) {
                        out.append(tableMd).append("\n\n");
                        total += tableMd.length() + 2;
                    }
                    if (tableTruncated[0]) {
                        truncated = true;
                        break;
                    }
                }
            }

            if (out.length() == 0) {
                return null; // 退给 Tika（文本框等结构可能仍可提取）
            }
            if (truncated) {
                out.append("*（文档内容过长，已截断，仅索引前面的部分内容）*\n");
            }
            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("parser", "docx");
            String title = documentCoreTitle(doc);
            if (title == null || !isMeaningfulTitle(title)) {
                title = firstHeading;
            }
            title = trimTitle(title);
            if (title != null) {
                metadata.put("suggestedTitle", title);
            }
            return ParseResult.success("text/markdown", out.toString().trim(), metadata);
        } catch (EncryptedDocumentException e) {
            return ParseResult.failure("Word 文档已加密，无法解析内容");
        } catch (Exception e) {
            log.warn("Structured docx parsing failed for {}, falling back: {}", fileName, e.getMessage());
            return null;
        }
    }

    private static String documentCoreTitle(XWPFDocument doc) {
        try {
            if (doc.getProperties() != null && doc.getProperties().getCoreProperties() != null) {
                return doc.getProperties().getCoreProperties().getTitle();
            }
        } catch (Exception ignored) {
            // 读取核心属性失败不影响正文解析
        }
        return null;
    }

    private static int docxHeadingLevel(XWPFParagraph paragraph, XWPFStyles styles) {
        try {
            var pPr = paragraph.getCTP().getPPr();
            if (pPr != null && pPr.isSetOutlineLvl()) {
                BigInteger val = pPr.getOutlineLvl().getVal();
                if (val != null) {
                    int level = val.intValue() + 1;
                    if (level >= 1 && level <= 6) {
                        return level;
                    }
                }
            }
        } catch (Exception ignored) {
            // 某些 Word 文档没有有效的 outlineLvl
        }
        String styleId = paragraph.getStyleID();
        String styleName = paragraphStyleName(styleId, styles);
        int level = parseHeadingLevel(styleName);
        if (level > 0) {
            return level;
        }
        return parseHeadingLevel(styleId);
    }

    private static String paragraphStyleName(String styleId, XWPFStyles styles) {
        if (styles == null || styleId == null) {
            return null;
        }
        try {
            XWPFStyle style = styles.getStyle(styleId);
            if (style != null) {
                return style.getName();
            }
        } catch (Exception ignored) {
            // 样式表缺失时按样式 ID 判断
        }
        return null;
    }

    /** 列表项：直接编号（numPr）或继承自列表样式（List Bullet/List Number/中文列表样式等） */
    private static boolean isListItem(XWPFParagraph paragraph, XWPFStyles styles) {
        if (paragraph.getNumID() != null) {
            return true;
        }
        String styleId = paragraph.getStyleID();
        return isListStyle(styleId) || isListStyle(paragraphStyleName(styleId, styles));
    }

    private static boolean isListStyle(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return false;
        }
        if (value.contains("列表") || value.contains("项目符号") || value.contains("编号")) {
            return true;
        }
        return value.contains("list") && (value.equals("list") || value.contains("bullet")
                || value.contains("number") || value.contains("paragraph") || value.contains("continue"));
    }

    private static int parseHeadingLevel(String raw) {
        if (raw == null) {
            return 0;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if (value.isEmpty()) {
            return 0;
        }
        Matcher matcher = HEADING_STYLE.matcher(value);
        if (matcher.matches()) {
            String digit = matcher.group(1);
            return switch (digit) {
                case "一" -> 1;
                case "二" -> 2;
                case "三" -> 3;
                case "四" -> 4;
                case "五" -> 5;
                case "六" -> 6;
                default -> Integer.parseInt(digit);
            };
        }
        // 中文版 Word 内置标题样式的 styleId 常为 "1"~"6"
        if (value.length() == 1 && value.charAt(0) >= '1' && value.charAt(0) <= '6') {
            return value.charAt(0) - '0';
        }
        return 0;
    }

    private static List<List<String>> extractDocxTable(XWPFTable table) {
        List<List<String>> rows = new ArrayList<>();
        for (XWPFTableRow row : table.getRows()) {
            List<String> cells = new ArrayList<>();
            boolean nonEmpty = false;
            for (XWPFTableCell cell : row.getTableCells()) {
                String value = escapeCell(cell.getText());
                if (!value.isEmpty()) {
                    nonEmpty = true;
                }
                cells.add(value);
            }
            if (nonEmpty) {
                rows.add(cells);
            }
        }
        return rows;
    }

    // ---------------------------------------------------------------- pptx

    private static final class SlideModel {
        String title;
        List<String> blocks = new ArrayList<>();
        List<String> pictureKeys = new ArrayList<>();
        String notes;
    }

    private ParseResult parsePptx(String fileName, byte[] content) {
        try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(content))) {
            List<XSLFSlide> slides = ppt.getSlides();
            if (slides.isEmpty()) {
                return null;
            }
            List<SlideModel> models = new ArrayList<>();
            Map<String, byte[]> uniqueImages = new LinkedHashMap<>();
            Set<String> seenImages = new HashSet<>();

            for (XSLFSlide slide : slides) {
                SlideModel model = new SlideModel();
                String slideTitle = normalizeInline(slide.getTitle());
                model.title = slideTitle.isEmpty() ? null : limitTitle(slideTitle);
                for (XSLFShape shape : slide.getShapes()) {
                    collectPptxShape(shape, model, seenImages, uniqueImages);
                }
                model.notes = extractPptxNotes(slide);
                models.add(model);
            }

            Map<String, String> imageTexts = new LinkedHashMap<>();
            if (ocrService != null && !uniqueImages.isEmpty()) {
                List<String> keys = new ArrayList<>(uniqueImages.keySet());
                List<byte[]> images = new ArrayList<>(uniqueImages.values());
                List<OcrService.OcrResult> results = ocrService.recognizeEmbedded(images,
                        Math.min(2, ocrService.defaultVisionBudget()));
                for (int i = 0; i < keys.size() && i < results.size(); i++) {
                    String text = results.get(i).text() == null ? "" : results.get(i).text().trim();
                    if (!text.isEmpty()) {
                        imageTexts.put(keys.get(i), text);
                    }
                }
            }

            StringBuilder body = new StringBuilder();
            String deckTitle = null;
            boolean truncated = false;
            int slideNo = 0;
            for (SlideModel model : models) {
                slideNo++;
                List<String> ocrBlocks = new ArrayList<>();
                for (String key : model.pictureKeys) {
                    String text = imageTexts.get(key);
                    if (text != null && !text.isBlank()) {
                        ocrBlocks.add(text);
                    }
                }
                String title = model.title;
                if (title == null && !ocrBlocks.isEmpty()) {
                    title = firstMeaningfulLine(ocrBlocks.get(0));
                }
                if (deckTitle == null && title != null) {
                    deckTitle = title;
                }
                StringBuilder slideMd = new StringBuilder();
                slideMd.append("## ").append(title != null ? title : "幻灯片 " + slideNo).append("\n");
                for (String block : model.blocks) {
                    slideMd.append("\n").append(block).append("\n");
                }
                for (String ocr : ocrBlocks) {
                    slideMd.append("\n图片文字：\n").append(ocr).append("\n");
                }
                if (model.notes != null && !model.notes.isBlank()) {
                    slideMd.append("\n> 备注：").append(model.notes.replace("\n", " ")).append("\n");
                }
                if (body.length() + slideMd.length() > MAX_PPTX_CHARS) {
                    truncated = true;
                    break;
                }
                body.append(slideMd).append("\n");
            }
            if (body.length() == 0) {
                return null;
            }
            StringBuilder out = new StringBuilder();
            if (deckTitle != null) {
                out.append("# ").append(deckTitle).append("\n\n");
            }
            out.append(body.toString().trim());
            if (truncated) {
                out.append("\n\n*（文档内容过长，已截断，仅索引前面的部分内容）*");
            }

            Map<String, String> metadata = new LinkedHashMap<>();
            metadata.put("parser", "pptx");
            if (deckTitle != null) {
                metadata.put("suggestedTitle", deckTitle);
            }
            return ParseResult.success("text/markdown", out.toString().trim(), metadata);
        } catch (EncryptedDocumentException e) {
            return ParseResult.failure("PPT 文档已加密，无法解析内容");
        } catch (Exception e) {
            log.warn("Structured pptx parsing failed for {}, falling back to Tika: {}", fileName, e.getMessage());
            return null;
        }
    }

    private void collectPptxShape(XSLFShape shape, SlideModel model, Set<String> seenImages,
                                  Map<String, byte[]> uniqueImages) {
        if (shape instanceof XSLFGroupShape group) {
            for (XSLFShape child : group.getShapes()) {
                collectPptxShape(child, model, seenImages, uniqueImages);
            }
            return;
        }
        if (shape instanceof XSLFTextShape textShape) {
            Placeholder placeholder = null;
            try {
                placeholder = textShape.getPlaceholder();
            } catch (Exception ignored) {
                // placeholder lookup is best-effort
            }
            if (placeholder == Placeholder.DATETIME || placeholder == Placeholder.SLIDE_NUMBER
                    || placeholder == Placeholder.FOOTER || placeholder == Placeholder.HEADER) {
                return;
            }
            if (placeholder == Placeholder.TITLE || placeholder == Placeholder.CENTERED_TITLE) {
                if (model.title == null) {
                    String title = normalizeInline(textShape.getText());
                    if (!title.isEmpty()) {
                        model.title = limitTitle(title);
                    }
                }
                return;
            }
            StringBuilder block = new StringBuilder();
            try {
                for (XSLFTextParagraph paragraph : textShape.getTextParagraphs()) {
                    String line = normalizeInline(paragraph.getText());
                    if (line.isEmpty()) {
                        continue;
                    }
                    boolean bullet = false;
                    int level = 0;
                    try {
                        bullet = paragraph.isBullet();
                        level = paragraph.getIndentLevel();
                    } catch (Exception ignored) {
                        // fall back to plain paragraph
                    }
                    if (bullet || level > 0) {
                        block.append("  ".repeat(Math.min(Math.max(level, 0), 4)))
                                .append("- ").append(line);
                    } else {
                        block.append(line);
                    }
                    block.append("\n");
                }
            } catch (Exception e) {
                log.debug("Failed to read pptx text paragraphs: {}", e.getMessage());
            }
            String text = block.toString().trim();
            if (!text.isEmpty()) {
                model.blocks.add(text);
            }
            return;
        }
        if (shape instanceof XSLFTable table) {
            List<List<String>> rows = new ArrayList<>();
            for (XSLFTableRow row : table.getRows()) {
                List<String> cells = new ArrayList<>();
                boolean nonEmpty = false;
                for (XSLFTableCell cell : row.getCells()) {
                    String value = escapeCell(cell.getText());
                    if (!value.isEmpty()) {
                        nonEmpty = true;
                    }
                    cells.add(value);
                }
                if (nonEmpty) {
                    rows.add(cells);
                }
            }
            if (!rows.isEmpty()) {
                String md = formatTable(rows, MAX_PPTX_CHARS, null, true);
                if (!md.isEmpty()) {
                    model.blocks.add(md);
                }
            }
            return;
        }
        if (shape instanceof XSLFPictureShape picture) {
            try {
                XSLFPictureData data = picture.getPictureData();
                if (data == null) {
                    return;
                }
                String contentType = data.getContentType() == null ? "" : data.getContentType().toLowerCase(Locale.ROOT);
                if (!(contentType.contains("png") || contentType.contains("jpeg") || contentType.contains("jpg")
                        || contentType.contains("bmp") || contentType.contains("gif"))) {
                    return;
                }
                byte[] bytes = data.getData();
                if (bytes == null || bytes.length == 0) {
                    return;
                }
                BufferedImage image = ImageIO.read(new ByteArrayInputStream(bytes));
                if (image == null) {
                    return;
                }
                boolean small = image.getWidth() < 160 || image.getHeight() < 100;
                if (small && bytes.length < 25_000) {
                    return; // skip icons / logos / bullets
                }
                String key = sha256Hex(bytes);
                if (seenImages.add(key)) {
                    uniqueImages.put(key, bytes);
                }
                model.pictureKeys.add(key);
            } catch (Exception e) {
                log.debug("Skipped pptx picture: {}", e.getMessage());
            }
        }
    }

    private static String extractPptxNotes(XSLFSlide slide) {
        try {
            XSLFNotes notes = slide.getNotes();
            if (notes == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (XSLFShape shape : notes.getShapes()) {
                if (shape instanceof XSLFTextShape textShape) {
                    String text = normalizeInline(textShape.getText());
                    if (!text.isEmpty()) {
                        if (sb.length() > 0) {
                            sb.append(" ");
                        }
                        sb.append(text);
                    }
                }
            }
            return sb.length() == 0 ? null : sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstMeaningfulLine(String text) {
        if (text == null) {
            return null;
        }
        for (String raw : text.split("\n")) {
            String line = raw.trim().replaceAll("^[#>*\\-\\s]+", "").trim();
            if (line.length() >= 2 && line.length() <= 60
                    && line.codePoints().anyMatch(cp -> Character.isLetterOrDigit(cp))) {
                return line;
            }
        }
        return null;
    }

    private static String limitTitle(String title) {
        String t = normalizeInline(title);
        if (t.isEmpty()) {
            return null;
        }
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(java.util.Arrays.hashCode(data));
        }
    }

    // ---------------------------------------------------------------- legacy text

    /** 非 UTF-8 的中文旧文本（GBK/GB18030）先按本地编码解码，避免 Tika 解出乱码 */
    private ParseResult parseLegacyText(String fileName, byte[] content) {
        if (isValidUtf8(content)) {
            return null;
        }
        String decoded = decodeStrict(content, Charset.forName("GB18030"));
        if (decoded == null) {
            return null;
        }
        if (!decoded.isEmpty() && decoded.charAt(0) == '﻿') {
            decoded = decoded.substring(1);
        }
        String text = decoded.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (text.isEmpty()) {
            return null;
        }
        boolean markdown = extensionOf(fileName).equals("md") || extensionOf(fileName).equals("markdown");
        return ParseResult.success(markdown ? "text/markdown" : "text/plain", text,
                Map.of("parser", "legacy-text"));
    }

    private static boolean isValidUtf8(byte[] bytes) {
        return decodeStrict(bytes, StandardCharsets.UTF_8) != null;
    }

    private static String decodeStrict(byte[] bytes, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            return decoder.decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    /** 解码 CSV/TSV 文本：优先 UTF-8（含 BOM/UTF-16 BOM），否则尝试 GB18030 */
    static String decodeText(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return "";
        }
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return new String(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return new String(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }
        String utf8 = decodeStrict(bytes, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }
        String gb = decodeStrict(bytes, Charset.forName("GB18030"));
        if (gb != null) {
            return gb;
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    // ---------------------------------------------------------------- markdown tables

    /**
     * 把二维单元格转换为 Markdown 表格，首行按启发式识别为表头（否则生成“列1、列2…”）。
     *
     * @param maxChars     输出预算，超出时截断并设置 truncated[0]
     * @param detectHeader 是否尝试把首行当表头
     */
    static String formatTable(List<List<String>> rawRows, int maxChars, boolean[] truncated,
                              boolean detectHeader) {
        if (rawRows == null || rawRows.isEmpty()) {
            return "";
        }
        List<List<String>> rows = new ArrayList<>();
        for (List<String> raw : rawRows) {
            if (raw == null) {
                continue;
            }
            List<String> cells = new ArrayList<>(raw.size());
            for (String value : raw) {
                cells.add(value == null ? "" : value);
            }
            rows.add(cells);
        }
        if (rows.isEmpty()) {
            return "";
        }
        int fullWidth = 0;
        for (List<String> row : rows) {
            fullWidth = Math.max(fullWidth, row.size());
        }
        // 仅保留出现过非空单元格的列
        List<Integer> usedColumns = new ArrayList<>();
        boolean columnsTruncated = false;
        for (int c = 0; c < fullWidth; c++) {
            boolean used = false;
            for (List<String> row : rows) {
                if (c < row.size() && !row.get(c).trim().isEmpty()) {
                    used = true;
                    break;
                }
            }
            if (!used) {
                continue;
            }
            if (usedColumns.size() >= MAX_COLUMNS) {
                columnsTruncated = true;
                break;
            }
            usedColumns.add(c);
        }
        if (usedColumns.isEmpty()) {
            return "";
        }

        int width = usedColumns.size();
        boolean headerPresent = detectHeader && looksLikeHeader(rows, usedColumns);
        List<String> headers = new ArrayList<>(width);
        for (int i = 0; i < width; i++) {
            int col = usedColumns.get(i);
            String name = headerPresent && col < rows.get(0).size() ? rows.get(0).get(col) : "";
            name = name.trim();
            if (name.isEmpty()) {
                name = "列" + (col + 1);
            }
            if (name.length() > 80) {
                name = name.substring(0, 80);
            }
            headers.add(name);
        }
        // 表头去重，避免多列同名导致语义混乱
        Map<String, Integer> seen = new LinkedHashMap<>();
        for (int i = 0; i < headers.size(); i++) {
            String base = headers.get(i);
            int count = seen.merge(base, 1, Integer::sum);
            if (count > 1) {
                headers.set(i, base + " (" + count + ")");
            }
        }

        int dataStart = headerPresent ? 1 : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("| ").append(String.join(" | ", headers)).append(" |\n");
        sb.append("|");
        for (int i = 0; i < width; i++) {
            sb.append(" --- |");
        }

        for (int r = dataStart; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            StringBuilder line = new StringBuilder("|");
            boolean hasValue = false;
            for (int col : usedColumns) {
                String value = col < row.size() ? row.get(col) : "";
                if (!value.isEmpty()) {
                    hasValue = true;
                }
                line.append(' ').append(value).append(" |");
            }
            if (!hasValue) {
                continue;
            }
            if (sb.length() + 1 + line.length() > maxChars) {
                if (truncated != null) {
                    truncated[0] = true;
                }
                break;
            }
            sb.append('\n').append(line);
        }
        if (columnsTruncated) {
            sb.append("\n\n*（列数过多，仅索引前 ").append(MAX_COLUMNS).append(" 列）*");
        }
        return sb.toString();
    }

    private static boolean looksLikeHeader(List<List<String>> rows, List<Integer> usedColumns) {
        if (rows.size() == 1) {
            return true;
        }
        List<String> first = rows.get(0);
        List<String> second = rows.get(1);
        int firstNumeric = 0;
        int firstNonEmpty = 0;
        for (int col : usedColumns) {
            String value = col < first.size() ? first.get(col).trim() : "";
            if (!value.isEmpty()) {
                firstNonEmpty++;
                if (isNumericLike(value)) {
                    firstNumeric++;
                }
            }
        }
        if (firstNonEmpty == 0) {
            return false;
        }
        if (firstNumeric == 0) {
            return true;
        }
        int secondNumeric = 0;
        for (int col : usedColumns) {
            String value = col < second.size() ? second.get(col).trim() : "";
            if (!value.isEmpty() && isNumericLike(value)) {
                secondNumeric++;
            }
        }
        return secondNumeric > firstNumeric;
    }

    private static boolean isNumericLike(String value) {
        return NUMERIC_LIKE.matcher(value.trim()).matches();
    }

    private static String escapeCell(String value) {
        if (value == null) {
            return "";
        }
        String s = value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        s = s.replaceAll(" {2,}", " ").trim();
        return s.replace("|", "\\|");
    }

    private static String normalizeInline(String value) {
        if (value == null) {
            return "";
        }
        String s = value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').replace('\t', ' ');
        return s.replaceAll(" {2,}", " ").trim();
    }

    private static String headingText(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("[\\r\\n]+", " ").trim();
    }

    private static boolean isDefaultSheetName(String name) {
        return name == null || name.isBlank() || DEFAULT_SHEET_NAME.matcher(name.trim()).matches();
    }

    private static boolean isMeaningfulTitle(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        // 上限放宽到 200，超长标题由 DocumentTitleService 按文件名上限统一截断
        return trimmed.length() >= 2 && trimmed.length() <= 200;
    }

    private static String trimTitle(String value) {
        if (!isMeaningfulTitle(value)) {
            return null;
        }
        String cleaned = value.replaceAll("\\s+", " ").trim();
        return cleaned.length() >= 2 ? cleaned : null;
    }

    /** 避免额外依赖，仅做简单 trim */
    private static final class TextUtilCompat {
        static String trimTrailing(String value) {
            return value == null ? "" : value.trim();
        }
    }
}
