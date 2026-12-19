package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 扫描件/图片 OCR 配置：本地 OCR 为主，视觉模型兜底（每份文档有调用页数上限，控制成本）。
 */
@Data
@ConfigurationProperties(prefix = "ocr")
public class OcrProperties {
    /** 总开关 */
    private boolean enabled = true;
    /** 本地 OCR（Windows 宿主使用 Windows.Media.Ocr；其他环境自动跳过） */
    private boolean localEnabled = true;
    /** 本地 OCR 结果不足/为空时是否调用 SiliconFlow 视觉模型兜底 */
    private boolean visionFallbackEnabled = true;
    /** 单份文档最多用视觉模型兜底的页数 */
    private int maxVisionPages = 20;
    /** 本地 OCR 认为“足够”的最少有效字符数；低于该值触发视觉模型兜底 */
    private int minPageChars = 20;
    /** 本地结果低于该字符数的稀疏页面（单页通知/证书等）也走视觉兜底，保证版面文字完整 */
    private int sparseVisionThreshold = 30;
    /** PDF 渲染 DPI（用于本地 OCR） */
    private int renderDpi = 200;
    /** PDF 最多处理的页数 */
    private int maxPages = 300;
    /** PDF 输出文本最大字符数 */
    private int maxChars = 2_000_000;
    /** 本地 OCR 语言（Windows OCR language tag） */
    private String localLanguage = "zh-Hans-CN";
    /** 本地 OCR 单批超时（毫秒） */
    private long localTimeoutMs = 60_000L;
}
