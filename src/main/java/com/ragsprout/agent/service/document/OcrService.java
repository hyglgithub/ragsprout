package com.ragsprout.agent.service.document;

import com.ragsprout.agent.integration.SiliconFlowClient;
import com.ragsprout.agent.config.OcrProperties;
import com.ragsprout.agent.config.SiliconFlowProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * 扫描页/图片文字识别：本地 OCR 为主（Windows 内置 OCR，零额外依赖、离线、快速），
 * 本地结果不足（空页/手写/低文本量）时按额度回落 SiliconFlow 视觉模型。
 */
@Slf4j
@Service
public class OcrService {

    public record OcrResult(String text, boolean visionUsed) {}

    private static final String VISION_OCR_SYSTEM =
            "你是精确的 OCR 文字识别引擎。请逐行忠实识别图片中的全部文字，保持原有顺序与换行；"
                    + "只输出识别到的文字，不要添加解释、标题或 Markdown 标记，不要编造看不清的内容。";
    private static final String VISION_OCR_USER = "请识别图片中的所有文字，只输出识别结果。";

    /** 中日韩字符/数字/全角标点之间的横向空白（Windows OCR 逐字插空格；不能吞掉换行） */
    private static final Pattern CJK_SPACE = Pattern.compile(
            "(?<=[0-9\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])[ \\t\\u00a0\\u3000]+"
                    + "(?=[0-9\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])");
    /** OCR 常把连字符识别成“一/—”，两侧是字母数字时还原为 - */
    private static final Pattern DIGIT_DASH = Pattern.compile(
            "(?<=[A-Za-z0-9])[ \\t]*[一—–−·•][ \\t]*(?=[A-Za-z0-9])");
    /** 日期分隔符被识别为点/中圆点：2026 . 04 . 17 -> 2026-04-17 */
    private static final Pattern DATE_SEP = Pattern.compile(
            "(?<!\\d)(\\d{4})[ \\t]*[.·•][ \\t]*(\\d{1,2})[ \\t]*[.·•][ \\t]*(\\d{1,2})(?!\\d)");
    /** 学年/年份区间：2023 . 2024 -> 2023-2024 */
    private static final Pattern YEAR_RANGE = Pattern.compile(
            "(?<!\\d)(\\d{4})[ \\t]*[.·•][ \\t]*(\\d{4})(?!\\d)");
    /** 数字之间的全角逗号（千分位）统一为半角 */
    private static final Pattern DIGIT_COMMA = Pattern.compile("(?<=\\d)[ \\t]*，[ \\t]*(?=\\d)");
    /** 宽幅稀疏页面（证书/奖状等大字号排版）判定：行数与有效字符都很有限，本地 OCR 易误识大号字样 */
    private static final int SPARSE_LANDSCAPE_MAX_LINES = 24;
    private static final int SPARSE_LANDSCAPE_MAX_CHARS = 500;

    private final OcrProperties config;
    private final SiliconFlowProperties siliconFlowConfig;
    private final SiliconFlowClient client;
    private final LocalOcrEngine localEngine;

    private final AtomicLong localPages = new AtomicLong();
    private final AtomicLong visionPages = new AtomicLong();
    private final AtomicLong failedPages = new AtomicLong();
    /** 视觉兜底并发执行（单次视觉调用较慢），线程数为有界常量，避免突发文档占满资源 */
    private final ExecutorService visionPool = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "ocr-vision-fallback");
        t.setDaemon(true);
        return t;
    });

    @Autowired
    public OcrService(OcrProperties config, SiliconFlowProperties siliconFlowConfig, SiliconFlowClient client) {
        this(config, siliconFlowConfig, client, new LocalOcrEngine(config));
    }

    OcrService(OcrProperties config, SiliconFlowProperties siliconFlowConfig, SiliconFlowClient client,
               LocalOcrEngine localEngine) {
        this.config = config;
        this.siliconFlowConfig = siliconFlowConfig;
        this.client = client;
        this.localEngine = localEngine;
    }

    @PreDestroy
    public void shutdown() {
        visionPool.shutdownNow();
    }

    public int defaultVisionBudget() {
        return config.getMaxVisionPages();
    }

    /**
     * 批量识别页面图片（PNG/JPEG）。先整批走本地 OCR；不足/稀疏的页在 visionBudget 内并行调用视觉模型兜底。
     */
    public List<OcrResult> recognizeBatch(List<byte[]> images, int visionBudget) {
        return recognizeInternal(images, visionBudget, config.getSparseVisionThreshold());
    }

    /** 文档内嵌图片（PPT 截图/图表）：只对本地识别为空的图片做视觉兜底，不对短文本重复调用模型 */
    public List<OcrResult> recognizeEmbedded(List<byte[]> images, int visionBudget) {
        return recognizeInternal(images, visionBudget, Math.min(0, config.getSparseVisionThreshold()));
    }

    private List<OcrResult> recognizeInternal(List<byte[]> images, int visionBudget, int sparseThreshold) {
        if (images == null || images.isEmpty() || !config.isEnabled()) {
            return new ArrayList<>();
        }
        List<String> localTexts = localEngine.recognize(images);
        OcrResult[] results = new OcrResult[images.size()];
        List<Integer> weakIndexes = new ArrayList<>();
        List<String> weakLocal = new ArrayList<>();

        for (int i = 0; i < images.size(); i++) {
            String local = cleanOcrText(i < localTexts.size() ? localTexts.get(i) : "");
            boolean acceptable = sparseThreshold <= 0
                    ? !local.isEmpty()
                    : isAdequate(local) && meaningfulCount(local) >= sparseThreshold
                            && !isSparseLandscapePage(images.get(i), local);
            if (acceptable) {
                localPages.incrementAndGet();
                results[i] = new OcrResult(local, false);
            } else {
                weakIndexes.add(i);
                weakLocal.add(local);
            }
        }

        int remainingVision = Math.max(0, visionBudget);
        int visionCount = canUseVision() ? Math.min(weakIndexes.size(), remainingVision) : 0;
        List<Future<String>> futures = new ArrayList<>();
        for (int k = 0; k < visionCount; k++) {
            final int imageIndex = weakIndexes.get(k);
            futures.add(visionPool.submit(() -> visionRecognize(images.get(imageIndex),
                    "page-" + (imageIndex + 1) + ".png")));
        }
        for (int k = 0; k < weakIndexes.size(); k++) {
            int i = weakIndexes.get(k);
            String local = weakLocal.get(k);
            String vision = "";
            if (k < visionCount) {
                try {
                    vision = futures.get(k).get(120, TimeUnit.SECONDS);
                } catch (Exception e) {
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    log.warn("Vision OCR fallback failed: {}", e.getMessage());
                    vision = "";
                }
            }
            String finalText = local;
            boolean usedVision = false;
            if (!vision.isEmpty() && (local.isEmpty() || isAdequate(vision))) {
                finalText = vision;
                usedVision = true;
            }
            if (finalText.isEmpty()) {
                failedPages.incrementAndGet();
            } else if (usedVision) {
                visionPages.incrementAndGet();
            } else {
                localPages.incrementAndGet();
            }
            results[i] = new OcrResult(finalText, usedVision);
        }
        return new ArrayList<>(List.of(results));
    }

    public OcrResult recognize(byte[] image, String name) {
        List<OcrResult> res = recognizeBatch(List.of(image), defaultVisionBudget());
        return res.isEmpty() ? new OcrResult("", false) : res.get(0);
    }

    private boolean canUseVision() {
        return config.isVisionFallbackEnabled()
                && siliconFlowConfig != null
                && siliconFlowConfig.isVisionEnabled()
                && siliconFlowConfig.getApiKey() != null
                && !siliconFlowConfig.getApiKey().isBlank();
    }

    private String visionRecognize(byte[] image, String name) {
        try {
            String dataUrl = ImageRecognitionService.toDataUrl(image, name);
            String raw = client.vision(VISION_OCR_SYSTEM, VISION_OCR_USER, dataUrl,
                    siliconFlowConfig.getVisionModel());
            return cleanOcrText(raw);
        } catch (Exception e) {
            log.warn("Vision OCR fallback failed for {}: {}", name, e.getMessage());
            return "";
        }
    }

    private boolean isAdequate(String text) {
        return meaningfulCount(text) >= Math.max(1, config.getMinPageChars());
    }

    private static boolean isSparseLandscapePage(byte[] image, String text) {
        if (!isLandscape(image)) {
            return false;
        }
        int lines = 0;
        for (String line : text.split("\n")) {
            if (!line.isBlank()) {
                lines++;
            }
        }
        return lines <= SPARSE_LANDSCAPE_MAX_LINES && meaningfulCount(text) < SPARSE_LANDSCAPE_MAX_CHARS;
    }

    private static boolean isLandscape(byte[] image) {
        if (image == null || image.length == 0) {
            return false;
        }
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(image));
            return src != null && src.getWidth() > src.getHeight();
        } catch (Exception e) {
            return false;
        }
    }

    private static int meaningfulCount(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int meaningful = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetterOrDigit(c) || (c >= 0x4E00 && c <= 0x9FFF)) {
                meaningful++;
            }
        }
        return meaningful;
    }

    /**
     * 清洗 OCR 文本：全角数字/字母转半角、去除中文间多余空格、修复数字间的连字符误识别、压缩空行。
     */
    public static String cleanOcrText(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder normalized = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c >= '０' && c <= '９') {
                c = (char) (c - 0xFEE0);
            } else if (c >= 'Ａ' && c <= 'Ｚ') {
                c = (char) (c - 0xFEE0);
            } else if (c >= 'ａ' && c <= 'ｚ') {
                c = (char) (c - 0xFEE0);
            } else if (c == '％') {
                c = '%';
            } else if (c == '＋') {
                c = '+';
            } else if (c == '－') {
                c = '-';
            } else if (c == '／') {
                c = '/';
            } else if (c == '．') {
                c = '.';
            }
            normalized.append(c);
        }
        String text = normalized.toString()
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .replace('\u00a0', ' ')
                .replace("\uFEFF", "");
        text = CJK_SPACE.matcher(text).replaceAll("");
        text = DIGIT_COMMA.matcher(text).replaceAll(",");
        text = DATE_SEP.matcher(text).replaceAll("$1-$2-$3");
        text = YEAR_RANGE.matcher(text).replaceAll("$1-$2");
        text = DIGIT_DASH.matcher(text).replaceAll("-");
        StringBuilder out = new StringBuilder(text.length());
        String[] lines = text.split("\n", -1);
        int blankRun = 0;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                blankRun++;
                if (blankRun <= 1 && out.length() > 0) {
                    out.append('\n');
                }
                continue;
            }
            blankRun = 0;
            out.append(trimmed).append('\n');
        }
        return out.toString().trim();
    }

    public long getLocalPages() {
        return localPages.get();
    }

    public long getVisionPages() {
        return visionPages.get();
    }

    public long getFailedPages() {
        return failedPages.get();
    }
}
