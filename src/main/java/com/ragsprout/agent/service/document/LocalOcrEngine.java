package com.ragsprout.agent.service.document;

import com.ragsprout.agent.config.OcrProperties;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * 本地 OCR：调用 Windows 10/11 内置 Windows.Media.Ocr（无需安装额外 OCR 引擎或模型）。
 * 仅作为“本地为主”的加速路径：不可用（非 Windows / 无 PowerShell / 策略受限）时返回空结果，
 * 由 {@link OcrService} 决定是否回落 SiliconFlow 视觉模型。
 */
@Slf4j
class LocalOcrEngine {

    private static final String SCRIPT_RESOURCE = "/ocr/win-ocr.ps1";
    private static final int MAX_BATCH = 8;

    private final OcrProperties config;
    private volatile Path scriptPath;
    private final AtomicBoolean warnedUnavailable = new AtomicBoolean(false);

    LocalOcrEngine(OcrProperties config) {
        this.config = config;
    }

    boolean isSupportedPlatform() {
        String os = System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 批量识别 PNG 图片，返回与输入等长的列表；识别失败的位置为空字符串。
     */
    List<String> recognize(List<byte[]> pngImages) {
        if (pngImages == null || pngImages.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> results = new ArrayList<>(Collections.nCopies(pngImages.size(), ""));
        if (!config.isLocalEnabled() || !isSupportedPlatform()) {
            return results;
        }
        for (int offset = 0; offset < pngImages.size(); offset += MAX_BATCH) {
            int end = Math.min(pngImages.size(), offset + MAX_BATCH);
            List<String> batch = recognizeChunk(pngImages.subList(offset, end));
            for (int i = 0; i < batch.size(); i++) {
                results.set(offset + i, batch.get(i));
            }
        }
        return results;
    }

    private List<String> recognizeChunk(List<byte[]> images) {
        List<String> out = new ArrayList<>(Collections.nCopies(images.size(), ""));
        Path tempDir = null;
        try {
            Path script = ensureScript();
            if (script == null) {
                return out;
            }
            tempDir = Files.createTempDirectory("ragsprout-ocr-");
            List<String> paths = new ArrayList<>(images.size());
            for (int i = 0; i < images.size(); i++) {
                Path img = tempDir.resolve(String.format("img-%03d.png", i));
                Files.write(img, preprocess(images.get(i)));
                paths.add(img.toAbsolutePath().toString());
            }
            String text = runOcr(script, tempDir, "list.txt", paths);
            if (text == null) {
                return out;
            }
            parseSections(text, images.size(), out);
            return out;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return out;
        } catch (Exception e) {
            warnUnavailable("local OCR unavailable: " + e.getMessage());
            return out;
        } finally {
            deleteQuietly(tempDir);
        }
    }

    private String runOcr(Path script, Path tempDir, String listName, List<String> paths) throws Exception {
        Path listFile = tempDir.resolve(listName);
        Files.write(listFile, String.join("\n", paths).getBytes(StandardCharsets.UTF_8));
        Process process = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-File", script.toAbsolutePath().toString(),
                "-ListFile", listFile.toAbsolutePath().toString(),
                "-Lang", config.getLocalLanguage() == null ? "zh-Hans-CN" : config.getLocalLanguage())
                .redirectErrorStream(true)
                .start();

        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        Thread reader = new Thread(() -> {
            try (InputStream in = process.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) >= 0) {
                    stdout.write(buf, 0, n);
                }
            } catch (IOException ignored) {
                // process ended
            }
        }, "ocr-stdout");
        reader.setDaemon(true);
        reader.start();

        boolean finished = process.waitFor(Math.max(5_000L, config.getLocalTimeoutMs()), TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            log.warn("Local OCR timed out after {} ms", config.getLocalTimeoutMs());
            return null;
        }
        reader.join(2_000L);
        String text = stdout.toString(StandardCharsets.UTF_8).replace("\uFEFF", "");
        if (process.exitValue() != 0 && !text.contains("@@FILE")) {
            warnUnavailable("local OCR process failed (exit=" + process.exitValue() + "): "
                    + abbreviate(text, 200));
            return null;
        }
        return text;
    }

    /**
     * 本地 OCR 预处理：转灰度、按分位数拉伸对比度、长边放大到约 1.5 倍（上限 2600px）。
     * 实测可显著改善 Windows OCR 对扫描件/幻灯片截图（细字、彩色标题、表格）的识别效果。
     */
    static byte[] preprocess(byte[] imageBytes) {
        if (imageBytes == null || imageBytes.length == 0) {
            return imageBytes;
        }
        try {
            BufferedImage src = ImageIO.read(new ByteArrayInputStream(imageBytes));
            if (src == null) {
                return imageBytes;
            }
            BufferedImage gray = contrastGray(src);
            int w = gray.getWidth();
            int h = gray.getHeight();
            int longest = Math.max(w, h);
            if (longest <= 0) {
                return imageBytes;
            }
            double targetLongest = longest > 2600 ? 2600.0 : Math.min(2600.0, longest * 1.5);
            double scale = targetLongest / longest;
            BufferedImage output = gray;
            if (Math.abs(scale - 1.0) > 0.02) {
                int tw = Math.max(1, (int) Math.round(w * scale));
                int th = Math.max(1, (int) Math.round(h * scale));
                BufferedImage scaled = new BufferedImage(tw, th, BufferedImage.TYPE_BYTE_GRAY);
                Graphics2D g = scaled.createGraphics();
                g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g.drawImage(gray, 0, 0, tw, th, null);
                g.dispose();
                output = scaled;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (!ImageIO.write(output, "png", out)) {
                return imageBytes;
            }
            return out.toByteArray();
        } catch (Exception e) {
            return imageBytes;
        }
    }

    private static BufferedImage contrastGray(BufferedImage src) {
        int w = src.getWidth();
        int h = src.getHeight();
        int[] lum = new int[w * h];
        int[] hist = new int[256];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int rgb = src.getRGB(x, y);
                int r = (rgb >> 16) & 0xFF;
                int g = (rgb >> 8) & 0xFF;
                int b = rgb & 0xFF;
                int l = (r * 77 + g * 150 + b * 29) >> 8;
                int idx = y * w + x;
                lum[idx] = l;
                hist[l]++;
            }
        }
        long total = (long) w * h;
        int low = 0;
        int high = 255;
        long lowTarget = total * 3 / 1000;   // 0.3%
        long highTarget = total * 997 / 1000; // 99.7%
        long acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= lowTarget) {
                low = i;
                break;
            }
        }
        acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= highTarget) {
                high = i;
                break;
            }
        }
        int span = Math.max(1, high - low);
        BufferedImage gray = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_GRAY);
        byte[] pixels = ((DataBufferByte) gray.getRaster().getDataBuffer()).getData();
        if (span < 8) {
            for (int i = 0; i < lum.length; i++) {
                pixels[i] = (byte) lum[i];
            }
            return gray;
        }
        for (int i = 0; i < lum.length; i++) {
            int v = (lum[i] - low) * 255 / span;
            pixels[i] = (byte) Math.max(0, Math.min(255, v));
        }
        return gray;
    }

    private static void parseSections(String output, int expected, List<String> out) {
        String[] lines = output.split("\\r?\\n");
        int current = -1;
        List<String> currentLines = null;
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("@@FILE ")) {
                if (currentLines != null && current >= 1 && current <= expected) {
                    out.set(current - 1, joinLines(currentLines));
                }
                try {
                    current = Integer.parseInt(trimmed.substring("@@FILE ".length()).trim());
                } catch (NumberFormatException e) {
                    current = -1;
                }
                currentLines = new ArrayList<>();
            } else if (trimmed.equals("@@END")) {
                if (currentLines != null && current >= 1 && current <= expected) {
                    out.set(current - 1, joinLines(currentLines));
                }
                current = -1;
                currentLines = null;
            } else if (currentLines != null) {
                if (trimmed.startsWith("@@ERROR")) {
                    continue;
                }
                if (!trimmed.isEmpty()) {
                    currentLines.add(trimmed);
                }
            }
        }
        if (currentLines != null && current >= 1 && current <= expected) {
            out.set(current - 1, joinLines(currentLines));
        }
    }

    private static String joinLines(List<String> lines) {
        return String.join("\n", lines);
    }

    private Path ensureScript() {
        Path path = scriptPath;
        if (path != null && Files.exists(path)) {
            return path;
        }
        synchronized (this) {
            if (scriptPath != null && Files.exists(scriptPath)) {
                return scriptPath;
            }
            try (InputStream in = LocalOcrEngine.class.getResourceAsStream(SCRIPT_RESOURCE)) {
                if (in == null) {
                    warnUnavailable("OCR helper script not found in classpath: " + SCRIPT_RESOURCE);
                    return null;
                }
                Path file = Files.createTempFile("ragsprout-win-ocr-", ".ps1");
                Files.write(file, in.readAllBytes());
                file.toFile().deleteOnExit();
                scriptPath = file;
                return file;
            } catch (IOException e) {
                warnUnavailable("cannot extract OCR helper script: " + e.getMessage());
                return null;
            }
        }
    }

    private void warnUnavailable(String message) {
        if (warnedUnavailable.compareAndSet(false, true)) {
            log.warn("{} (falling back to vision model when enabled)", message);
        } else {
            log.debug(message);
        }
    }

    private static void deleteQuietly(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // best effort temp cleanup
                }
            });
        } catch (IOException ignored) {
            // best effort temp cleanup
        }
    }

    private static String abbreviate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
