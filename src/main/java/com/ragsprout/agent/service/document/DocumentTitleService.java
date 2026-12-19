package com.ragsprout.agent.service.document;

import com.ragsprout.agent.common.util.TextUtil;

import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自动文档标题：当上传文件名是无意义默认名（IMG_xxx、微信图片_xxx、新建 Microsoft Word 文档等）时，
 * 使用解析出的标题（Word 标题/表格工作表名/图片识别标题/Markdown 首标题）重命名文档元数据。
 * 原始文件按 docId 存储，不受影响；用户手动重命名过或文件名本身有意义时不会触发。
 */
public final class DocumentTitleService {

    private static final Pattern GENERIC_NAME = Pattern.compile(
            "^(?:"
                    + "screenshot.*"
                    + "|(?:img|dsc|dscn|pic|photo|image|picture|screen[\\s_-]?shot|snipaste|wx_camera_|mmexport)"
                    + "[\\s_-]*[\\d\\s_:.()\\-]*"
                    + "|(?:untitled|document|file|sheet|工作表)[\\s_-]*\\d*"
                    + "|(?:微信图片|微信截图|屏幕截图|手机截图|截屏|截图|图片|照片|扫描件|扫描图片|qq图片|qq截图|钉钉截图|钉钉图片|未命名|无标题|新建文档|新建文本文档|文本文档|工作簿)[\\s_-]*\\d*"
                    + "|新建\\s*(?:microsoft\\s*)?(?:word|excel|powerpoint|ppt|wps)?\\s*(?:文档|工作表|演示文稿)\\s*\\d*"
                    + "|[0-9a-f]{16,}"
                    + "|\\d{8}[_\\-]?\\d{4,6}"
                    + ")$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MD_HEADING = Pattern.compile("^#{1,3}\\s+(.+)$");
    private static final Pattern MARKDOWN_DECORATION = Pattern.compile("[*_`~]+");

    private DocumentTitleService() {}

    /**
     * 返回应使用的文档名：仅当原文件名属于默认/无意义名称且建议标题有效时替换。
     * 否则原样返回 {@code originalFileName}。
     */
    public static String resolveName(String originalFileName, String suggestedTitle) {
        if (originalFileName == null || originalFileName.isBlank()) {
            return originalFileName;
        }
        int dot = originalFileName.lastIndexOf('.');
        String ext = dot > 0 ? originalFileName.substring(dot) : "";
        String base = dot > 0 ? originalFileName.substring(0, dot) : originalFileName;
        if (!isGenericName(base)) {
            return originalFileName;
        }
        String title = sanitizeTitle(suggestedTitle);
        if (title == null || isGenericName(title) || title.equalsIgnoreCase(base.trim())) {
            return originalFileName;
        }
        int extBytes = ext.getBytes(StandardCharsets.UTF_8).length;
        int maxTitleBytes = 250 - extBytes;
        if (maxTitleBytes < 8) {
            return originalFileName;
        }
        String bounded = TextUtil.truncateUtf8(title, maxTitleBytes);
        bounded = bounded.replaceAll("^[\\s._\\-]+|[\\s._\\-]+$", "").trim();
        if (bounded.length() < 2 || !hasMeaningfulChar(bounded)) {
            return originalFileName;
        }
        String candidate = bounded + ext;
        if (candidate.length() > 255) {
            int budgetChars = Math.max(2, 255 - ext.length());
            bounded = bounded.substring(0, budgetChars).replaceAll("[\\s._\\-]+$", "").trim();
            if (bounded.length() < 2) {
                return originalFileName;
            }
            candidate = bounded + ext;
        }
        return candidate;
    }

    public static boolean isGenericName(String base) {
        if (base == null) {
            return false;
        }
        String trimmed = base.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        return GENERIC_NAME.matcher(trimmed).matches();
    }

    static String sanitizeTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.replace(' ', ' ')
                .replaceAll("[\\r\\n\\t]+", " ")
                .replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", " ")
                .replaceAll("\\s+", " ")
                .replaceAll("^[\\s._\\-]+|[\\s._\\-]+$", "");
        s = MARKDOWN_DECORATION.matcher(s).replaceAll(" ").replaceAll("\\s+", " ").trim();
        if (s.length() > 60) {
            s = s.substring(0, 60).trim();
        }
        if (s.length() < 2 || !hasMeaningfulChar(s)) {
            return null;
        }
        return s;
    }

    private static boolean hasMeaningfulChar(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isLetterOrDigit(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 自动命名后把解析文本里携带的原文件名同步替换为新名称 */
    public static String renameContentReferences(String content, String originalName, String effectiveName) {
        if (content == null || originalName == null || effectiveName == null) {
            return content;
        }
        if (content.startsWith("# " + originalName)) {
            return "# " + effectiveName + content.substring(2 + originalName.length());
        }
        String imagePrefix = "图片文件：" + originalName;
        if (content.startsWith(imagePrefix)) {
            return "图片文件：" + effectiveName + content.substring(imagePrefix.length());
        }
        return content;
    }

    /** 从 Markdown 正文提取第一个有效标题（跳过围栏代码块），用于默认文件名的自动命名 */
    public static String extractHeading(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        String fence = null;
        String[] lines = content.split("\n");
        int scanned = 0;
        for (String line : lines) {
            if (scanned++ > 300) {
                break;
            }
            String trimmed = line.stripLeading().trim();
            if (fence != null) {
                if (trimmed.startsWith(fence)) {
                    fence = null;
                }
                continue;
            }
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                fence = trimmed.startsWith("```") ? "```" : "~~~";
                continue;
            }
            Matcher matcher = MD_HEADING.matcher(trimmed);
            if (!matcher.matches()) {
                continue;
            }
            String heading = matcher.group(1).trim()
                    .replaceAll("\\s+#+$", "")
                    .replaceAll("[*_`~]+", " ")
                    .replaceAll("\\s+", " ")
                    .trim();
            if (heading.length() >= 2 && heading.length() <= 40 && hasMeaningfulChar(heading)) {
                return heading;
            }
        }
        return null;
    }
}
