package com.ragsprout.agent.service.document;

import com.ragsprout.agent.integration.MilvusVectorClient;
import com.ragsprout.agent.config.RagProperties;
import com.ragsprout.agent.config.UrlImportProperties;
import com.ragsprout.agent.common.exception.RagException;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.repository.DocumentRepository;
import com.ragsprout.agent.service.embedding.EmbeddingService;
import com.ragsprout.agent.service.knowledge.KnowledgeService;
import com.ragsprout.agent.common.util.TextUtil;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 单篇网页链接导入：抓取 HTML（含中文编码识别）→ 提取标题/作者/发布时间/正文/图片 →
 * 生成 Markdown 文档 → 切片、向量化并写入 Milvus 与 SQLite（与上传共用去重与回滚语义）。
 * 默认禁止访问内网/本机地址（SSRF 防护），重定向逐跳校验。
 */
@Slf4j
@Service
public class UrlImportService {

    public static final String SOURCE_NAME = "网页导入";
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_TITLE_CHARS = 120;
    private static final int MAX_NAME_BYTES = 250;

    private static final Pattern CHARSET_PARAM = Pattern.compile("(?i)charset\\s*=\\s*[\"']?([A-Za-z0-9_\\-]+)");
    private static final Pattern META_CHARSET = Pattern.compile(
            "(?i)<meta[^>]+charset\\s*=\\s*[\"']?\\s*([A-Za-z0-9_\\-]+)");
    private static final Pattern DATE_PATTERN = Pattern.compile(
            "(\\d{4})\\s*[-/.年]\\s*(\\d{1,2})\\s*[-/.月]\\s*(\\d{1,2})\\s*日?(?:\\s*(\\d{1,2})[:：](\\d{2}))?");
    private static final Pattern AUTHOR_PREFIX = Pattern.compile("^(作者|撰文|文|记者|编辑|责编|by)\\s*[:：]?\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern AUTHOR_CUT = Pattern.compile("\\s*(?:[·|｜•]|\\d{4}[-/年]|发布于|来源).*$");

    private static final Set<String> NOISE_TAGS = Set.of(
            "script", "style", "noscript", "template", "iframe", "svg", "canvas", "form",
            "nav", "footer", "header", "aside", "button", "input", "select", "textarea");
    private static final Set<String> NOISE_TOKENS = Set.of(
            "ad", "ads", "advert", "advertisement", "advertising", "banner", "recommend", "recommended",
            "related", "share", "social", "qr", "qrcode", "comment", "comments", "sidebar", "footer", "header",
            "nav", "navbar", "menu", "breadcrumb", "copyright", "newsletter", "subscribe", "popup", "modal",
            "toolbar", "hot", "hotlist", "rank", "reading", "guess", "reward", "sponsor", "sponsored");
    private static final Set<String> INLINE_TAGS = Set.of(
            "a", "span", "strong", "b", "em", "i", "u", "s", "small", "sub", "sup", "mark", "label",
            "abbr", "cite", "q", "time", "code", "font", "del", "ins", "kbd", "samp", "var", "wbr");
    private static final Set<String> BLOCK_TAGS = Set.of(
            "p", "div", "section", "article", "main", "header", "footer", "aside", "nav", "figure",
            "figcaption", "address", "details", "summary", "dl", "dt", "dd", "center");

    private final UrlImportProperties config;
    private final KnowledgeService knowledgeService;
    private final ChunkService chunkService;
    private final EmbeddingService embeddingService;
    private final MilvusVectorClient milvusClient;
    private final DocumentRepository documentRepository;
    private final FileStorageService fileStorageService;
    private final RagProperties ragConfig;
    private final OkHttpClient httpClient;

    public UrlImportService(UrlImportProperties config, KnowledgeService knowledgeService, ChunkService chunkService,
                            EmbeddingService embeddingService, MilvusVectorClient milvusClient,
                            DocumentRepository documentRepository, FileStorageService fileStorageService,
                            RagProperties ragConfig) {
        this.config = config;
        this.knowledgeService = knowledgeService;
        this.chunkService = chunkService;
        this.embeddingService = embeddingService;
        this.milvusClient = milvusClient;
        this.documentRepository = documentRepository;
        this.fileStorageService = fileStorageService;
        this.ragConfig = ragConfig;
        this.httpClient = new OkHttpClient.Builder()
                .connectTimeout(Math.max(1000, config.getConnectTimeoutMs()), TimeUnit.MILLISECONDS)
                .readTimeout(Math.max(1000, config.getReadTimeoutMs()), TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build();
    }

    /** 导入结果：文档信息 + 网页元数据（供前端展示与接口返回） */
    public Map<String, Object> importUrl(String rawUrl, String folderId) {
        if (!config.isEnabled()) {
            throw new RagException("URL_IMPORT_DISABLED", "网页链接导入功能未启用");
        }
        String url = normalizeUrl(rawUrl);
        String targetFolder = folderId == null || folderId.isBlank() ? null : folderId;
        if (targetFolder != null) {
            knowledgeService.requireFolder(targetFolder);
        }

        Map<String, Object> existingByUrl = documentRepository.findByImportUrl(url);
        if (existingByUrl != null) {
            return existingResponse(existingByUrl, "该链接已导入，已定位到原文档");
        }

        FetchedPage page = fetchPage(url);
        ExtractedArticle article = extractArticle(page.url, page.body, page.contentType);
        String content = article.content();
        if (content == null || meaningfulChars(content) < Math.max(1, config.getMinContentChars())) {
            throw new RagException("URL_CONTENT_EMPTY", "未能从该网页提取到正文内容（可能是 404、登录页或非文章页面）");
        }

        String title = cleanTitle(article.title());
        if (title == null || title.isBlank()) {
            title = hostOf(URI.create(page.url));
        }
        String author = trimToNull(article.author());
        String publishTime = trimToNull(article.publishTime());
        String now = LocalDateTime.now().toString();
        String fileName = buildDocumentName(title);
        String markdown = buildDocumentMarkdown(title, page.url, author, publishTime, content);
        byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
        String fileHash = sha256Hex(bytes);

        Map<String, Object> existingByHash = documentRepository.findByHash(fileHash);
        if (existingByHash != null) {
            String docId = String.valueOf(existingByHash.get("doc_id"));
            try {
                if (existingByHash.get("import_url") == null) {
                    documentRepository.updateImportInfo(docId, url, now);
                }
            } catch (Exception e) {
                log.debug("Failed to tag duplicate document with import url: {}", e.getMessage());
            }
            return existingResponse(existingByHash, "相同内容已存在，已定位到原文档");
        }

        List<Chunk> chunks = chunkService.chunkText(markdown, ragConfig.getChunkSize(),
                ragConfig.getChunkOverlap(), SOURCE_NAME, "text/markdown");
        if (chunks.isEmpty()) {
            throw new RagException("URL_CONTENT_EMPTY", "网页正文过短，无法生成切片");
        }
        List<String> texts = chunks.stream().map(Chunk::getContent).toList();
        List<double[]> embeddings = embeddingService.embedBatch(texts);

        String docId = UUID.randomUUID().toString();
        String citationUrl = "/knowledge/" + docId + "/chunks";
        String truncatedName = TextUtil.truncateUtf8(fileName, MAX_NAME_BYTES);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("chunk_text", chunks.get(i).getContent());
            row.put("text_dense", embeddings.get(i));
            row.put("doc_id", docId);
            row.put("source", truncatedName);
            row.put("source_url", citationUrl);
            rows.add(row);
        }

        int sortOrder = knowledgeService.nextTopSortOrder(targetFolder);
        String filePath = null;
        boolean milvusInserted = false;
        try {
            filePath = fileStorageService.store(docId, "import.md", bytes);
            milvusClient.insert(rows);
            milvusInserted = true;
            documentRepository.saveChunkOrder(docId, sortedChunkIds(docId));
            documentRepository.save(docId, fileName, SOURCE_NAME, chunks.size(), fileHash, filePath,
                    targetFolder, sortOrder);
            documentRepository.updateImportInfo(docId, url, now);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", docId);
            result.put("name", fileName);
            result.put("title", title);
            result.put("source", SOURCE_NAME);
            result.put("uploadTime", now);
            result.put("chunkCount", chunks.size());
            result.put("folderId", targetFolder);
            result.put("sortOrder", sortOrder);
            result.put("indexed", true);
            result.put("importUrl", url);
            result.put("importedAt", now);
            if (author != null) {
                result.put("author", author);
            }
            if (publishTime != null) {
                result.put("publishTime", publishTime);
            }
            log.info("Imported URL {} as document {} ({} chunks): {}", url, docId, chunks.size(), title);
            return result;
        } catch (Exception e) {
            log.error("Failed to save imported url {}: {}", url, e.getMessage());
            if (milvusInserted) {
                try {
                    milvusClient.deleteByDocId(docId);
                } catch (Exception cleanup) {
                    log.warn("Failed to roll back Milvus chunks for imported doc {}: {}", docId, cleanup.getMessage());
                }
            }
            try {
                documentRepository.deleteChunkOrder(docId);
            } catch (Exception ignored) {
                // best-effort rollback
            }
            if (filePath != null) {
                try {
                    fileStorageService.delete(filePath);
                } catch (Exception ignored) {
                    // best-effort rollback
                }
            }
            if (e instanceof RagException re) {
                throw re;
            }
            throw new RagException("URL_IMPORT_FAILED", "保存网页文档失败：" + e.getMessage(), e);
        }
    }

    // ------------------------------------------------------------ HTTP fetch

    record FetchedPage(String url, String body, String contentType) {}

    private String normalizeUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new RagException("INVALID_URL", "请输入网页链接");
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new RagException("INVALID_URL", "链接格式不正确");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new RagException("INVALID_URL", "仅支持 http/https 网页链接");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new RagException("INVALID_URL", "链接缺少有效的域名");
        }
        if (trimmed.length() > 2048) {
            throw new RagException("INVALID_URL", "链接过长");
        }
        // 去掉 fragment，避免同一篇文章因锚点重复导入
        try {
            URI cleaned = new URI(uri.getScheme(), uri.getRawUserInfo(), uri.getHost(), uri.getPort(),
                    uri.getRawPath(), uri.getRawQuery(), null);
            return cleaned.toString();
        } catch (URISyntaxException e) {
            return trimmed;
        }
    }

    private FetchedPage fetchPage(String startUrl) {
        String current = startUrl;
        int maxRedirects = Math.min(MAX_REDIRECTS, Math.max(0, config.getMaxRedirects()));
        for (int hops = 0; hops <= maxRedirects; hops++) {
            URI uri;
            try {
                uri = new URI(current);
            } catch (URISyntaxException e) {
                throw new RagException("INVALID_URL", "链接格式不正确");
            }
            validateTarget(uri);
            Request request = new Request.Builder()
                    .url(current)
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
                            + "(KHTML, like Gecko) Chrome/124.0 Safari/537.36")
                    .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                    .get()
                    .build();
            try (Response response = httpClient.newCall(request).execute()) {
                int code = response.code();
                if (code >= 300 && code < 400) {
                    String location = response.header("Location");
                    if (location == null || location.isBlank()) {
                        throw new RagException("URL_FETCH_FAILED", "网页重定向缺少目标地址（HTTP " + code + "）");
                    }
                    current = uri.resolve(location.trim()).toString();
                    continue;
                }
                if (!response.isSuccessful()) {
                    throw new RagException("URL_FETCH_FAILED", "网页请求失败（HTTP " + code + "）");
                }
                String contentType = response.header("Content-Type", "");
                String lowerType = contentType.toLowerCase(Locale.ROOT);
                if (!(lowerType.isEmpty() || lowerType.contains("html") || lowerType.contains("xml")
                        || lowerType.contains("text/plain"))) {
                    throw new RagException("URL_UNSUPPORTED_CONTENT", "仅支持导入网页（HTML/文本）链接");
                }
                ResponseBody body = response.body();
                byte[] bytes = body == null ? new byte[0] : readLimited(body, config.getMaxBytes());
                Charset charset = detectCharset(contentType, bytes);
                String html = decodeBytes(bytes, charset);
                return new FetchedPage(current, html, contentType);
            } catch (IOException e) {
                throw new RagException("URL_FETCH_FAILED", "无法访问该网页：" + safeMessage(e), e);
            }
        }
        throw new RagException("URL_FETCH_FAILED", "网页重定向次数过多");
    }

    private void validateTarget(URI uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw new RagException("INVALID_URL", "仅支持 http/https 网页链接");
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new RagException("INVALID_URL", "链接缺少有效的域名");
        }
        if (config.isAllowPrivateHosts()) {
            return;
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);
        if (lowerHost.equals("localhost") || lowerHost.endsWith(".localhost")
                || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")) {
            throw new RagException("URL_BLOCKED", "出于安全考虑，不允许导入内网或本机地址");
        }
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            for (InetAddress address : addresses) {
                if (isBlockedAddress(address)) {
                    throw new RagException("URL_BLOCKED", "出于安全考虑，不允许导入内网或本机地址");
                }
            }
        } catch (UnknownHostException e) {
            throw new RagException("URL_FETCH_FAILED", "无法解析域名：" + host);
        }
    }

    static boolean isBlockedAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return true;
        }
        byte[] raw = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = raw[0] & 0xFF;
            int second = raw[1] & 0xFF;
            if (first == 0 || first == 10 || first == 127 || first >= 224) {
                return true;
            }
            if (first == 100 && second >= 64 && second <= 127) {
                return true; // carrier-grade NAT 100.64.0.0/10
            }
            if (first == 169 && second == 254) {
                return true;
            }
            if (first == 172 && second >= 16 && second <= 31) {
                return true;
            }
            if (first == 192 && second == 168) {
                return true;
            }
            if (first == 198 && (second == 18 || second == 19)) {
                return true;
            }
            return false;
        }
        if (address instanceof Inet6Address) {
            int first = raw[0] & 0xFF;
            if ((first & 0xFE) == 0xFC) {
                return true; // unique local fc00::/7
            }
            if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) >= 0x80) {
                return true; // link local fe80::/10
            }
        }
        return false;
    }

    private static byte[] readLimited(ResponseBody body, int maxBytes) throws IOException {
        int limit = Math.max(1024, maxBytes);
        try (InputStream in = body.byteStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (out.size() + n > limit) {
                    throw new RagException("URL_CONTENT_TOO_LARGE", "网页内容过大，无法导入");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    static Charset detectCharset(String contentType, byte[] bytes) {
        if (contentType != null) {
            Matcher m = CHARSET_PARAM.matcher(contentType);
            if (m.find()) {
                Charset cs = charsetForName(m.group(1));
                if (cs != null) {
                    return cs;
                }
            }
        }
        int scanLen = Math.min(bytes.length, 4096);
        String head = new String(bytes, 0, scanLen, StandardCharsets.ISO_8859_1);
        Matcher m = META_CHARSET.matcher(head);
        if (m.find()) {
            Charset cs = charsetForName(m.group(1));
            if (cs != null) {
                return cs;
            }
        }
        return null;
    }

    private static Charset charsetForName(String name) {
        try {
            String cleaned = name.trim().replace("\"", "").replace("'", "");
            if (cleaned.equalsIgnoreCase("gb2312") || cleaned.equalsIgnoreCase("gbk")) {
                cleaned = "GB18030";
            }
            return Charset.forName(cleaned);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String decodeBytes(byte[] bytes, Charset charset) {
        if (charset != null) {
            return new String(bytes, charset);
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

    private static String decodeStrict(byte[] bytes, Charset charset) {
        try {
            return charset.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    // ------------------------------------------------------------ HTML extraction

    record ExtractedArticle(String title, String author, String publishTime, String content) {}

    static ExtractedArticle extractArticle(String url, String html, String contentType) {
        String fallbackTitle = hostOf(URI.create(url));
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("text/plain")) {
            String text = html.trim();
            return new ExtractedArticle(fallbackTitle, null, null, text);
        }
        Document doc = Jsoup.parse(html == null ? "" : html, url);
        doc.outputSettings().prettyPrint(false);

        String title = extractTitle(doc);
        String author = extractAuthor(doc);
        String publishTime = extractPublishTime(doc);

        Element contentRoot = selectContentRoot(doc, url);
        String markdown = contentRoot == null ? "" : cleanupMarkdown(renderElement(contentRoot, title));
        if (markdown.isBlank()) {
            return new ExtractedArticle(title != null ? title : fallbackTitle, author, publishTime, "");
        }
        return new ExtractedArticle(title != null ? title : fallbackTitle, author, publishTime, markdown);
    }

    private static String extractTitle(Document doc) {
        Element wechat = doc.getElementById("activity-name");
        if (wechat != null && !wechat.text().isBlank()) {
            return normalizeInline(wechat.text());
        }
        String og = firstMeta(doc, "meta[property=og:title]", "meta[name=twitter:title]", "meta[name=title]");
        if (og != null) {
            return cleanPageTitle(og);
        }
        Element h1 = doc.selectFirst("article h1, main h1, h1");
        if (h1 != null && !h1.text().isBlank()) {
            return normalizeInline(h1.text());
        }
        return cleanPageTitle(doc.title());
    }

    private static String extractAuthor(Document doc) {
        Element wechatName = doc.getElementById("js_name");
        if (wechatName != null && !wechatName.text().isBlank()) {
            return cleanAuthor(wechatName.text());
        }
        String meta = firstMeta(doc, "meta[name=author]", "meta[property=article:author]",
                "meta[property=og:article:author]", "meta[name=twitter:creator]");
        if (meta != null && !meta.isBlank()) {
            return cleanAuthor(meta);
        }
        Element byline = doc.selectFirst(".byline, .author, .article-author, .post-author, [rel=author], "
                + "[class*=author], [id*=author]");
        if (byline != null && !byline.text().isBlank()) {
            return cleanAuthor(byline.text());
        }
        return null;
    }

    private static String cleanAuthor(String raw) {
        if (raw == null) {
            return null;
        }
        String s = normalizeInline(raw);
        s = AUTHOR_PREFIX.matcher(s).replaceFirst("");
        s = AUTHOR_CUT.matcher(s).replaceFirst("");
        s = s.replaceAll("^[\\s:：\\-·|]+|[\\s:：\\-·|]+$", "").trim();
        if (s.isEmpty() || s.length() > 40) {
            return null;
        }
        return s;
    }

    private static String extractPublishTime(Document doc) {
        Element wechatTime = doc.getElementById("publish_time");
        if (wechatTime != null) {
            String t = normalizeDate(wechatTime.text());
            if (t != null) {
                return t;
            }
        }
        String meta = firstMeta(doc, "meta[property=article:published_time]",
                "meta[property=og:article:published_time]", "meta[property=og:published_time]",
                "meta[name=publishdate]", "meta[name=pubdate]", "meta[name=publish_time]",
                "meta[name=date]", "meta[itemprop=datePublished]");
        if (meta != null) {
            String t = normalizeDate(meta);
            if (t != null) {
                return t;
            }
        }
        // 优先使用 <time> 的可见文本 / datetime 属性
        for (Element time : doc.select("time")) {
            String t = normalizeDate(time.text());
            if (t == null) {
                t = normalizeDate(time.attr("datetime"));
            }
            if (t != null) {
                return t;
            }
        }
        for (Element el : doc.select("[class*=publish], [class*=date], [class*=time], .byline, .meta, .article-meta")) {
            String t = normalizeDate(el.text());
            if (t != null) {
                return t;
            }
        }
        return null;
    }

    private static String normalizeDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        Matcher m = DATE_PATTERN.matcher(raw);
        if (!m.find()) {
            return null;
        }
        int year = Integer.parseInt(m.group(1));
        int month = Integer.parseInt(m.group(2));
        int day = Integer.parseInt(m.group(3));
        if (month < 1 || month > 12 || day < 1 || day > 31) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day));
        if (m.group(4) != null && m.group(5) != null) {
            int hour = Integer.parseInt(m.group(4));
            int minute = Integer.parseInt(m.group(5));
            if (hour >= 0 && hour <= 23 && minute >= 0 && minute <= 59) {
                sb.append(String.format(Locale.ROOT, " %02d:%02d", hour, minute));
            }
        }
        return sb.toString();
    }

    private static String firstMeta(Document doc, String... selectors) {
        for (String selector : selectors) {
            Element el = doc.selectFirst(selector);
            if (el != null) {
                String value = el.attr("content");
                if (value == null || value.isBlank()) {
                    value = el.text();
                }
                if (value != null && !value.isBlank()) {
                    return value.trim();
                }
            }
        }
        return null;
    }

    private static String cleanPageTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String title = normalizeInline(raw);
        if (title.isEmpty()) {
            return null;
        }
        // 去掉“标题 - 站点名”/“标题_站点名”形式的站点后缀
        String[] parts = title.split("\\s+[-|–—_]\\s+");
        if (parts.length > 1 && parts[0].trim().length() >= 4) {
            title = parts[0].trim();
        }
        return title;
    }

    private static String cleanTitle(String raw) {
        if (raw == null) {
            return null;
        }
        String title = normalizeInline(raw)
                .replaceAll("[\\x00-\\x1F\\x7F]", "")
                .trim();
        if (title.length() > MAX_TITLE_CHARS) {
            title = title.substring(0, MAX_TITLE_CHARS).trim();
        }
        return title.isEmpty() ? null : title;
    }

    private static Element selectContentRoot(Document doc, String url) {
        // 1) 微信公众号正文容器
        if (url != null && (url.contains("mp.weixin.qq.com") || doc.getElementById("js_content") != null)) {
            Element wechat = doc.getElementById("js_content");
            if (wechat != null && meaningfulChars(wechat.text()) >= 20) {
                removeNoise(wechat);
                return wechat;
            }
        }
        // 2) 通用正文候选：移除明显噪声后再按文本量/段落数/链接密度打分
        removeNoise(doc.body());
        Element best = null;
        double bestScore = 0;
        for (Element el : doc.select("article, main, [role=main], div, section")) {
            String text = el.text();
            int chars = meaningfulChars(text);
            if (chars < 20) {
                continue;
            }
            int paragraphs = el.select("p").size();
            int linkChars = el.select("a").text().length();
            double linkDensity = Math.min(0.95, (double) linkChars / Math.max(1, text.length()));
            double score = chars * (1.0 - linkDensity) + paragraphs * 25.0;
            String tag = el.normalName();
            if (tag.equals("article") || tag.equals("main") || "main".equals(el.attr("role"))) {
                score *= 1.15;
            }
            if (score > bestScore) {
                bestScore = score;
                best = el;
            }
        }
        return best != null ? best : doc.body();
    }

    private static void removeNoise(Element root) {
        if (root == null) {
            return;
        }
        for (String tag : NOISE_TAGS) {
            root.select(tag).remove();
        }
        for (Element el : new ArrayList<>(root.select("*"))) {
            if (el.parent() == null) {
                continue;
            }
            if (isNoiseElement(el)) {
                el.remove();
            }
        }
    }

    private static boolean isNoiseElement(Element el) {
        String id = el.id();
        if (!id.isBlank() && hasNoiseToken(id)) {
            return true;
        }
        String cls = el.className();
        if (cls != null && !cls.isBlank()) {
            for (String token : cls.toLowerCase(Locale.ROOT).split("\\s+")) {
                if (hasNoiseToken(token)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasNoiseToken(String raw) {
        for (String token : raw.toLowerCase(Locale.ROOT).split("[^a-z0-9]+")) {
            if (!token.isEmpty() && NOISE_TOKENS.contains(token)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ DOM -> Markdown

    private static String renderElement(Element root, String pageTitle) {
        StringBuilder sb = new StringBuilder();
        renderNode(root, sb, pageTitle);
        return sb.toString();
    }

    private static void renderNode(Node node, StringBuilder sb, String pageTitle) {
        if (node instanceof TextNode textNode) {
            String text = textNode.getWholeText().replaceAll("\\s+", " ");
            sb.append(text);
            return;
        }
        if (!(node instanceof Element el)) {
            return;
        }
        String tag = el.normalName();
        switch (tag) {
            case "script", "style", "noscript", "iframe", "svg", "canvas", "form", "button", "input",
                    "select", "textarea", "template" -> {
                // skipped
            }
            case "br" -> sb.append('\n');
            case "hr" -> {
                ensureNewlines(sb, 2);
                sb.append("---\n\n");
            }
            case "p" -> {
                ensureNewlines(sb, 2);
                renderChildren(el, sb, pageTitle);
                ensureNewlines(sb, 2);
            }
            case "h1", "h2", "h3", "h4", "h5", "h6" -> {
                String text = normalizeInline(el.text());
                if (text.isEmpty()) {
                    return;
                }
                if (tag.equals("h1") && pageTitle != null && normalizeKey(text).equals(normalizeKey(pageTitle))) {
                    return; // 正文里的 h1 与文档标题重复时省略
                }
                int level = tag.charAt(1) - '0';
                ensureNewlines(sb, 2);
                sb.append("#".repeat(Math.max(1, Math.min(6, level)))).append(' ').append(text).append("\n\n");
            }
            case "ul", "ol" -> {
                ensureNewlines(sb, 2);
                renderList(el, sb, 0, pageTitle);
                ensureNewlines(sb, 2);
            }
            case "pre" -> {
                String code = el.wholeText().replace("\r\n", "\n").replace('\r', '\n').strip();
                ensureNewlines(sb, 2);
                sb.append("```\n").append(code).append("\n```\n\n");
            }
            case "blockquote" -> {
                String text = normalizeInline(el.text());
                ensureNewlines(sb, 2);
                for (String line : text.split("\n")) {
                    sb.append("> ").append(line).append('\n');
                }
                sb.append('\n');
            }
            case "table" -> {
                String md = renderTable(el);
                if (!md.isEmpty()) {
                    ensureNewlines(sb, 2);
                    sb.append(md).append("\n\n");
                }
            }
            case "img" -> appendImage(el, sb);
            default -> {
                if (INLINE_TAGS.contains(tag)) {
                    renderChildren(el, sb, pageTitle);
                } else {
                    boolean block = BLOCK_TAGS.contains(tag) || hasBlockChildren(el);
                    if (block) {
                        ensureNewlines(sb, 1);
                        renderChildren(el, sb, pageTitle);
                        ensureNewlines(sb, 2);
                    } else {
                        renderChildren(el, sb, pageTitle);
                    }
                }
            }
        }
    }

    private static void renderChildren(Element el, StringBuilder sb, String pageTitle) {
        for (Node child : el.childNodes()) {
            renderNode(child, sb, pageTitle);
        }
    }

    private static void renderList(Element list, StringBuilder sb, int depth, String pageTitle) {
        boolean ordered = "ol".equals(list.normalName());
        int index = 1;
        for (Element li : list.children()) {
            if (!"li".equals(li.normalName())) {
                continue;
            }
            sb.append("  ".repeat(Math.min(depth, 4)));
            sb.append(ordered ? (index++) + ". " : "- ");
            for (Node child : li.childNodes()) {
                if (child instanceof Element ce && ("ul".equals(ce.normalName()) || "ol".equals(ce.normalName()))) {
                    continue;
                }
                renderNode(child, sb, pageTitle);
            }
            trimTrailingSpacesOnLastLine(sb);
            sb.append('\n');
            for (Element child : li.children()) {
                if ("ul".equals(child.normalName()) || "ol".equals(child.normalName())) {
                    renderList(child, sb, depth + 1, pageTitle);
                }
            }
        }
    }

    private static void appendImage(Element el, StringBuilder sb) {
        String src = el.attr("data-src");
        if (src.isBlank()) {
            src = el.attr("src");
        }
        src = src.trim();
        if (src.isEmpty() || src.startsWith("data:") || src.toLowerCase(Locale.ROOT).startsWith("javascript:")) {
            return;
        }
        String resolved = src;
        try {
            if (el.baseUri() != null && !el.baseUri().isBlank()) {
                resolved = URI.create(el.baseUri()).resolve(src).toString();
            }
        } catch (Exception ignored) {
            resolved = src;
        }
        String alt = normalizeInline(el.attr("alt"));
        ensureNewlines(sb, 1);
        sb.append("![").append(alt).append("](").append(resolved).append(")\n");
    }

    private static String renderTable(Element table) {
        List<List<String>> rows = new ArrayList<>();
        for (Element tr : table.select("tr")) {
            List<String> cells = new ArrayList<>();
            for (Element cell : tr.children()) {
                String tag = cell.normalName();
                if (tag.equals("td") || tag.equals("th")) {
                    cells.add(normalizeInline(cell.text()).replace("|", "\\|"));
                }
            }
            if (!cells.isEmpty() && cells.stream().anyMatch(c -> !c.isEmpty())) {
                rows.add(cells);
            }
        }
        if (rows.isEmpty()) {
            return "";
        }
        int width = 0;
        for (List<String> row : rows) {
            width = Math.max(width, row.size());
        }
        List<String> headers = new ArrayList<>();
        List<String> first = rows.get(0);
        for (int c = 0; c < width; c++) {
            String name = c < first.size() ? first.get(c) : "";
            headers.add(name.isEmpty() ? "列" + (c + 1) : name);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("| ").append(String.join(" | ", headers)).append(" |\n");
        sb.append("|");
        for (int c = 0; c < width; c++) {
            sb.append(" --- |");
        }
        for (int r = 1; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            sb.append("\n|");
            for (int c = 0; c < width; c++) {
                sb.append(' ').append(c < row.size() ? row.get(c) : "").append(" |");
            }
        }
        return sb.toString();
    }

    private static boolean hasBlockChildren(Element el) {
        for (Element child : el.children()) {
            String tag = child.normalName();
            if (tag.equals("p") || tag.equals("div") || tag.equals("section") || tag.equals("article")
                    || tag.equals("ul") || tag.equals("ol") || tag.matches("h[1-6]") || tag.equals("pre")
                    || tag.equals("table") || tag.equals("blockquote") || tag.equals("figure")) {
                return true;
            }
        }
        return false;
    }

    private static void ensureNewlines(StringBuilder sb, int count) {
        if (sb.length() == 0) {
            return;
        }
        int trailing = 0;
        for (int i = sb.length() - 1; i >= 0 && sb.charAt(i) == '\n'; i--) {
            trailing++;
        }
        // 先去掉上一行行尾空格，避免产生只有空格的“伪空行”
        if (trailing < count) {
            int end = sb.length();
            while (end > 0 && sb.charAt(end - 1) != '\n' && Character.isWhitespace(sb.charAt(end - 1))) {
                end--;
            }
            if (end < sb.length()) {
                sb.setLength(end);
            }
        }
        for (int i = trailing; i < count; i++) {
            sb.append('\n');
        }
    }

    private static void trimTrailingSpacesOnLastLine(StringBuilder sb) {
        int end = sb.length();
        while (end > 0 && sb.charAt(end - 1) != '\n' && Character.isWhitespace(sb.charAt(end - 1))) {
            end--;
        }
        sb.setLength(end);
    }

    static String cleanupMarkdown(String raw) {
        if (raw == null) {
            return "";
        }
        String[] lines = raw.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        StringBuilder out = new StringBuilder();
        int blankRun = 0;
        for (String line : lines) {
            String trimmedRight = line.stripTrailing();
            if (trimmedRight.isBlank()) {
                blankRun++;
                if (blankRun <= 1 && out.length() > 0) {
                    out.append('\n');
                }
                continue;
            }
            blankRun = 0;
            out.append(trimmedRight).append('\n');
        }
        String cleaned = out.toString().replaceAll("\\n{3,}", "\n\n").trim();
        return cleaned;
    }

    // ------------------------------------------------------------ helpers

    private static String buildDocumentMarkdown(String title, String url, String author, String publishTime,
                                                String content) {
        StringBuilder md = new StringBuilder();
        md.append("# ").append(title).append("\n\n");
        md.append("> 来源：").append(url).append("\n");
        if (author != null) {
            md.append("> 作者：").append(author).append("\n");
        }
        if (publishTime != null) {
            md.append("> 发布时间：").append(publishTime).append("\n");
        }
        md.append("\n");
        md.append(content);
        return md.toString().trim() + "\n";
    }

    private static String buildDocumentName(String title) {
        String base = title == null ? "网页导入" : title;
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 0x20 || c == '\\' || c == '/' || c == ':' || c == '*' || c == '?' || c == '"'
                    || c == '<' || c == '>' || c == '|') {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        String cleaned = sb.toString().replaceAll("\\s+", " ").replaceAll("^[\\s._-]+|[\\s._-]+$", "").trim();
        if (cleaned.isEmpty()) {
            cleaned = "网页导入";
        }
        if (cleaned.length() > 120) {
            cleaned = cleaned.substring(0, 120).trim();
        }
        String suffix = ".md";
        String bounded = TextUtil.truncateUtf8(cleaned, MAX_NAME_BYTES - suffix.length()).trim();
        if (bounded.length() < 1) {
            bounded = "网页导入";
        }
        if (bounded.length() + suffix.length() > 255) {
            bounded = bounded.substring(0, 255 - suffix.length());
        }
        return bounded + suffix;
    }

    private Map<String, Object> existingResponse(Map<String, Object> row, String warning) {
        int chunks = row.get("chunk_count") instanceof Number n ? n.intValue() : 0;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", row.get("doc_id"));
        result.put("name", row.get("name"));
        result.put("source", row.get("source"));
        result.put("uploadTime", row.get("upload_time"));
        result.put("chunkCount", chunks);
        result.put("folderId", row.get("folder_id"));
        result.put("sortOrder", row.get("sort_order") instanceof Number n ? n.intValue() : 0);
        result.put("indexed", chunks > 0);
        if (row.get("import_url") != null) {
            result.put("importUrl", row.get("import_url"));
        }
        if (row.get("import_time") != null) {
            result.put("importedAt", row.get("import_time"));
        }
        result.put("duplicate", true);
        result.put("warning", warning);
        return result;
    }

    private List<Long> sortedChunkIds(String docId) {
        List<Long> ids = new ArrayList<>();
        var results = milvusClient.queryByDocId(docId);
        if (results == null) {
            return ids;
        }
        for (var result : results) {
            Object rawId = result.getEntity() != null ? result.getEntity().get("id") : null;
            if (rawId == null) {
                continue;
            }
            try {
                ids.add(Long.parseLong(String.valueOf(rawId)));
            } catch (NumberFormatException ignored) {
                // ignore malformed id
            }
        }
        ids.sort(Long::compareTo);
        return ids;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            return Integer.toHexString(Arrays.hashCode(bytes));
        }
    }

    private static String hostOf(URI uri) {
        String host = uri != null && uri.getHost() != null ? uri.getHost() : "网页";
        return host.startsWith("www.") ? host.substring(4) : host;
    }

    private static String normalizeInline(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace('\u00a0', ' ').replaceAll("\\s+", " ").trim();
    }

    private static String normalizeKey(String raw) {
        return raw == null ? "" : raw.replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
    }

    private static String trimToNull(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        return s.isEmpty() ? null : s;
    }

    private static int meaningfulChars(String text) {
        if (text == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                count++;
            }
        }
        return count;
    }

    private static String safeMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) {
            return e.getClass().getSimpleName();
        }
        return message.length() > 120 ? message.substring(0, 120) : message;
    }
}
