package com.ragsprout.agent.service.document;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.SiliconFlowProperties;
import com.ragsprout.agent.common.exception.RagException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 图片内容识别：调用多模态模型生成画面描述与 OCR 文字，作为图片文档的可检索文本。
 * 大图会先等比缩小并转成 JPEG 再发送，避免超出模型/请求大小限制。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ImageRecognitionService {

    /** 发送给多模态模型的最长边像素 */
    static final int MAX_DIMENSION = 1600;
    /** 原图直接发送的最大字节数，超过则缩放压缩 */
    static final int MAX_DIRECT_BYTES = 4 * 1024 * 1024;

    private static final String SYSTEM_PROMPT =
            "你是知识库图片识别助手。请准确描述图片内容并识别其中的文字，只输出纯文本，不要使用 Markdown 标记，不要编造看不清的内容。";
    private static final String USER_PROMPT =
            "请按以下格式输出，每项独占一行：\n"
                    + "标题：<不超过 20 字的概括标题>\n"
                    + "描述：<1-3 句画面内容描述；照片描述场景与主体，截图描述界面用途>\n"
                    + "文字：<逐行完整识别图片中的全部文字；没有文字则写“无”>";
    private static final Pattern TITLE_LINE = Pattern.compile("^标题\\s*[:：]\\s*(.+)$");

    private final SiliconFlowClient client;
    private final SiliconFlowProperties config;

    public record ImageDescription(String text, String title) {}

    public ImageDescription describe(byte[] content, String fileName) {
        if (content == null || content.length == 0) {
            throw new RagException.GenerationException("图片内容为空，无法识别");
        }
        if (!config.isVisionEnabled()) {
            throw new RagException.GenerationException("图片识别功能未启用，请在配置中开启 siliconflow.vision-enabled");
        }
        String dataUrl = toDataUrl(content, fileName);
        String raw = client.vision(SYSTEM_PROMPT, USER_PROMPT, dataUrl, config.getVisionModel());
        if (raw == null || raw.isBlank()) {
            throw new RagException.GenerationException("图片识别服务未返回有效内容");
        }
        return format(raw.trim(), fileName);
    }

    static ImageDescription format(String raw, String fileName) {
        String title = null;
        List<String> bodyLines = new ArrayList<>();
        for (String line : raw.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            // 去掉模型偶尔附带的 Markdown 加粗/标题标记
            String normalized = trimmed.replaceAll("^[#*`\\s]+", "").replaceAll("[*`\\s]+$", "");
            Matcher matcher = TITLE_LINE.matcher(normalized);
            if (title == null && matcher.matches()) {
                title = cleanTitle(matcher.group(1));
                continue;
            }
            bodyLines.add(trimmed);
        }
        String body = String.join("\n", bodyLines).trim();
        if (body.isEmpty()) {
            body = raw;
        }
        String text = "图片文件：" + fileName + "\n" + body;
        return new ImageDescription(text, title);
    }

    private static String cleanTitle(String value) {
        if (value == null) {
            return null;
        }
        String title = value.trim()
                .replaceAll("^[\\s\"'“”‘’「」『』《》]+", "")
                .replaceAll("[\\s\"'“”‘’「」『』《》。.，,！!]+$", "")
                .replaceAll("\\s+", " ");
        if (title.length() < 2 || title.length() > 60) {
            return null;
        }
        return title;
    }

    static String toDataUrl(byte[] content, String fileName) {
        String originalMime = detectMime(fileName, content);
        try {
            BufferedImage image = ImageIO.read(new ByteArrayInputStream(content));
            if (image != null) {
                boolean needsScale = image.getWidth() > MAX_DIMENSION
                        || image.getHeight() > MAX_DIMENSION
                        || content.length > MAX_DIRECT_BYTES;
                if (needsScale) {
                    BufferedImage scaled = scaleDown(image);
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    if (!ImageIO.write(scaled, "jpg", out)) {
                        throw new RagException.GenerationException("图片压缩失败");
                    }
                    return "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
                }
                String mime = originalMime != null ? originalMime : "image/png";
                return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(content);
            }
        } catch (RagException e) {
            throw e;
        } catch (Exception e) {
            log.warn("ImageIO failed to read {}: {}", fileName, e.getMessage());
        }
        if (content.length > MAX_DIRECT_BYTES) {
            throw new RagException.GenerationException("图片过大或格式无法识别，请压缩后重试");
        }
        String mime = originalMime != null ? originalMime : "image/jpeg";
        return "data:" + mime + ";base64," + Base64.getEncoder().encodeToString(content);
    }

    private static BufferedImage scaleDown(BufferedImage source) {
        int width = source.getWidth();
        int height = source.getHeight();
        double ratio = Math.min((double) MAX_DIMENSION / width, (double) MAX_DIMENSION / height);
        if (ratio > 1.0) {
            ratio = 1.0;
        }
        int targetWidth = Math.max(1, (int) Math.round(width * ratio));
        int targetHeight = Math.max(1, (int) Math.round(height * ratio));
        BufferedImage scaled = new BufferedImage(targetWidth, targetHeight, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = scaled.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, targetWidth, targetHeight);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(source, 0, 0, targetWidth, targetHeight, null);
        g.dispose();
        return scaled;
    }

    static String detectMime(String fileName, byte[] content) {
        String ext = "";
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0 && dot < fileName.length() - 1) {
                ext = fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
            }
        }
        String byExt = switch (ext) {
            case "png" -> "image/png";
            case "jpg", "jpeg" -> "image/jpeg";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "bmp" -> "image/bmp";
            case "tif", "tiff" -> "image/tiff";
            default -> null;
        };
        if (byExt != null) {
            return byExt;
        }
        return detectMimeFromMagic(content);
    }

    static String detectMimeFromMagic(byte[] content) {
        if (content == null || content.length < 4) {
            return null;
        }
        if ((content[0] & 0xFF) == 0x89 && content[1] == 'P' && content[2] == 'N' && content[3] == 'G') {
            return "image/png";
        }
        if ((content[0] & 0xFF) == 0xFF && (content[1] & 0xFF) == 0xD8) {
            return "image/jpeg";
        }
        if (content[0] == 'G' && content[1] == 'I' && content[2] == 'F') {
            return "image/gif";
        }
        if (content[0] == 'B' && content[1] == 'M') {
            return "image/bmp";
        }
        if (content.length >= 12 && content[0] == 'R' && content[1] == 'I' && content[2] == 'F' && content[3] == 'F'
                && content[8] == 'W' && content[9] == 'E' && content[10] == 'B' && content[11] == 'P') {
            return "image/webp";
        }
        if ((content[0] == 'I' && content[1] == 'I' && (content[2] & 0xFF) == 0x2A && content[3] == 0x00)
                || (content[0] == 'M' && content[1] == 'M' && content[2] == 0x00 && (content[3] & 0xFF) == 0x2A)) {
            return "image/tiff";
        }
        return null;
    }
}
