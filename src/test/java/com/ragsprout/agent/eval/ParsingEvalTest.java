package com.ragsprout.agent.eval;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.ragsprout.agent.domain.Chunk;
import com.ragsprout.agent.domain.ParseResult;
import com.ragsprout.agent.service.document.ChunkService;
import com.ragsprout.agent.service.document.DocumentService;
import com.ragsprout.agent.service.document.DocumentTitleService;
import com.ragsprout.agent.common.util.TextUtil;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Document parsing + chunking evaluation suite.
 *
 * Reads eval/local/manifest/parsing.json (real + synthetic corpus) and writes:
 *   eval/reports/parsing.{json,md}
 *   eval/reports/chunking.{json,md}
 *
 * Measurement-only: a low score is reported as a gap, it does not fail the build.
 */
@SpringBootTest
@ActiveProfiles("test")
class ParsingEvalTest {

    private static final int CHUNK_SIZE = 500;
    private static final int CHUNK_OVERLAP = 50;

    @Autowired
    private DocumentService documentService;

    @Autowired
    private ChunkService chunkService;

    private record CategoryAgg(int total, int passed, int expectedSuccess, int succeeded,
                               int phraseTotal, int phraseMatched, long totalMs, int chunked,
                               int chunkInvariantPassed, int chunkPhraseTotal, int chunkPhraseMatched,
                               List<String> failures) {
        static CategoryAgg empty() {
            return new CategoryAgg(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, new ArrayList<>());
        }
    }

    @Test
    void evaluateParsingAndChunking() throws Exception {
        Path local = EvalSupport.localRoot();
        JsonObject manifest = EvalSupport.readJson(local.resolve("manifest/parsing.json"));
        JsonArray items = manifest.getAsJsonArray("items");

        Map<String, CategoryAgg> aggs = new TreeMap<>();
        List<JsonObject> parseItems = new ArrayList<>();
        List<JsonObject> chunkItems = new ArrayList<>();
        int total = 0;
        int passed = 0;
        int phraseTotal = 0;
        int phraseMatched = 0;

        for (var el : items) {
            JsonObject item = el.getAsJsonObject();
            String category = EvalSupport.str(item, "category", "unknown");
            if (category.startsWith("url")) {
                continue; // URL import is measured by the URL import suite
            }
            total++;
            String id = EvalSupport.str(item, "id", "?");
            String kind = EvalSupport.str(item, "kind", "?");
            String relPath = EvalSupport.str(item, "path", "");
            JsonObject expect = item.has("expect") ? item.getAsJsonObject("expect") : new JsonObject();
            boolean expectSuccess = !expect.has("shouldSucceed") || expect.get("shouldSucceed").getAsBoolean();
            List<String> requiredPhrases = EvalSupport.strList(expect, "requiredPhrases");
            List<String> requiredOrder = EvalSupport.strList(expect, "requiredOrder");
            List<String> forbiddenPhrases = EvalSupport.strList(expect, "forbiddenPhrases");
            int minChars = expect.has("minChars") ? expect.get("minChars").getAsInt() : 0;
            String expectedTitle = EvalSupport.str(expect, "suggestedTitleContains", null);

            Path file = local.resolve(relPath);
            JsonObject itemReport = new JsonObject();
            itemReport.addProperty("id", id);
            itemReport.addProperty("kind", kind);
            itemReport.addProperty("category", category);
            itemReport.addProperty("format", EvalSupport.str(item, "format", ""));
            itemReport.addProperty("path", relPath);

            CategoryAgg agg = aggs.computeIfAbsent(category, k -> CategoryAgg.empty());
            phraseTotal += requiredPhrases.size();
            agg = new CategoryAgg(agg.total() + 1, agg.passed(), agg.expectedSuccess() + (expectSuccess ? 1 : 0),
                    agg.succeeded(), agg.phraseTotal() + requiredPhrases.size(), agg.phraseMatched(),
                    agg.totalMs(), agg.chunked(), agg.chunkInvariantPassed(), agg.chunkPhraseTotal(),
                    agg.chunkPhraseMatched(), agg.failures());

            ParseResult result = null;
            String exception = null;
            byte[] bytes = Files.readAllBytes(file);
            long started = System.nanoTime();
            try {
                result = documentService.parseDocument(file.getFileName().toString(), bytes);
            } catch (Exception e) {
                exception = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            boolean success = result != null && result.isSuccess();
            String content = success && result.getContent() != null ? result.getContent() : "";
            String normalized = EvalSupport.normalize(content);

            List<String> missing = new ArrayList<>();
            List<String> orderBroken = new ArrayList<>();
            List<String> forbiddenFound = new ArrayList<>();
            String titleProblem = null;
            int matched = 0;
            if (success) {
                for (String phrase : requiredPhrases) {
                    if (EvalSupport.containsPhrase(normalized, phrase)) {
                        matched++;
                    } else {
                        missing.add(phrase);
                    }
                }
                int from = 0;
                for (String phrase : requiredOrder) {
                    int at = normalized.indexOf(EvalSupport.normalize(phrase), from);
                    if (at < 0) {
                        orderBroken.add(phrase);
                    } else {
                        from = at;
                    }
                }
                for (String phrase : forbiddenPhrases) {
                    if (EvalSupport.containsPhrase(normalized, phrase)) {
                        forbiddenFound.add(phrase);
                    }
                }
                if (expectedTitle != null) {
                    String title = result.getMetadata() != null
                            ? result.getMetadata().get("suggestedTitle") : null;
                    if (title == null && TextUtil.isMarkdown(result.getMimeType())) {
                        title = DocumentTitleService.extractHeading(content);
                    }
                    if (title == null || !EvalSupport.containsPhrase(EvalSupport.normalize(title), expectedTitle)) {
                        titleProblem = "suggestedTitle=" + title;
                    }
                }
            }

            boolean passedItem;
            String failReason = null;
            if (!expectSuccess) {
                passedItem = !success;
                if (!passedItem) {
                    failReason = "expected failure but parsed " + content.length() + " chars";
                }
            } else if (!success) {
                passedItem = false;
                failReason = exception != null ? exception
                        : "parse failed: " + (result != null ? result.getErrorMessage() : "null result");
            } else {
                passedItem = content.length() >= minChars && missing.isEmpty() && orderBroken.isEmpty()
                        && forbiddenFound.isEmpty() && titleProblem == null;
                if (!passedItem) {
                    List<String> parts = new ArrayList<>();
                    if (content.length() < minChars) {
                        parts.add("chars " + content.length() + " < " + minChars);
                    }
                    if (!missing.isEmpty()) {
                        parts.add("missing " + missing.size() + "/" + requiredPhrases.size() + ": " + missing);
                    }
                    if (!orderBroken.isEmpty()) {
                        parts.add("order broken: " + orderBroken);
                    }
                    if (!forbiddenFound.isEmpty()) {
                        parts.add("forbidden found: " + forbiddenFound);
                    }
                    if (titleProblem != null) {
                        parts.add(titleProblem);
                    }
                    failReason = String.join("; ", parts);
                }
            }
            phraseMatched += matched;
            if (passedItem) {
                passed++;
            } else {
                agg.failures().add(id + ": " + failReason);
            }

            itemReport.addProperty("success", success);
            itemReport.addProperty("passed", passedItem);
            itemReport.addProperty("elapsedMs", elapsedMs);
            itemReport.addProperty("chars", content.length());
            itemReport.addProperty("mimeType", success ? String.valueOf(result.getMimeType()) : null);
            if (success) {
                // 留存解析输出便于定位缺口（报告目录本地、不入 git）
                try {
                    Path dumpDir = EvalSupport.reportsDir().resolve("parsed");
                    Files.createDirectories(dumpDir);
                    Files.writeString(dumpDir.resolve(id.replace(':', '_') + ".txt"), content);
                } catch (Exception ignored) {
                    // dump is diagnostic only
                }
                if (result.getMetadata() != null && !result.getMetadata().isEmpty()) {
                    JsonObject meta = new JsonObject();
                    result.getMetadata().forEach(meta::addProperty);
                    itemReport.add("metadata", meta);
                }
            }
            if (result != null && !success) {
                itemReport.addProperty("errorMessage", result.getErrorMessage());
            }
            if (exception != null) {
                itemReport.addProperty("exception", exception);
            }
            if (!missing.isEmpty()) {
                itemReport.add("missingPhrases", EvalSupport.toJsonArray(missing));
            }
            if (!orderBroken.isEmpty()) {
                itemReport.add("orderBroken", EvalSupport.toJsonArray(orderBroken));
            }
            if (!forbiddenFound.isEmpty()) {
                itemReport.add("forbiddenFound", EvalSupport.toJsonArray(forbiddenFound));
            }
            if (titleProblem != null) {
                itemReport.addProperty("titleProblem", titleProblem);
            }
            if (failReason != null) {
                itemReport.addProperty("failReason", failReason);
            }
            parseItems.add(itemReport);

            agg = new CategoryAgg(agg.total(), agg.passed() + (passedItem ? 1 : 0), agg.expectedSuccess(),
                    agg.succeeded() + (success ? 1 : 0), agg.phraseTotal(),
                    agg.phraseMatched() + matched, agg.totalMs() + elapsedMs, agg.chunked(),
                    agg.chunkInvariantPassed(), agg.chunkPhraseTotal(), agg.chunkPhraseMatched(),
                    agg.failures());

            // ---- chunking evaluation for everything parsed successfully ----
            if (success && !content.isBlank()) {
                JsonObject chunkReport = new JsonObject();
                chunkReport.addProperty("id", id);
                chunkReport.addProperty("kind", kind);
                chunkReport.addProperty("category", category);
                long cStart = System.nanoTime();
                List<Chunk> chunks = chunkService.chunkText(content, CHUNK_SIZE, CHUNK_OVERLAP, "eval",
                        result.getMimeType());
                long cMs = (System.nanoTime() - cStart) / 1_000_000;
                List<String> texts = chunks.stream().map(Chunk::getContent).toList();
                List<String> violations = new ArrayList<>();
                int maxLen = 0;
                int blank = 0;
                StringBuilder joined = new StringBuilder();
                for (String t : texts) {
                    if (t == null || t.isBlank()) {
                        blank++;
                        continue;
                    }
                    maxLen = Math.max(maxLen, t.length());
                    if (t.length() > CHUNK_SIZE) {
                        violations.add("chunk length " + t.length() + " > " + CHUNK_SIZE);
                    }
                    joined.append(EvalSupport.normalize(t)).append('\n');
                }
                if (blank > 0) {
                    violations.add(blank + " blank chunks");
                }
                if (texts.isEmpty()) {
                    violations.add("no chunks produced");
                }
                List<String> chunkMissing = new ArrayList<>();
                for (String phrase : requiredPhrases) {
                    if (!joined.toString().contains(EvalSupport.normalize(phrase))) {
                        chunkMissing.add(phrase);
                    }
                }
                if (!chunkMissing.isEmpty()) {
                    violations.add("chunk coverage missing " + chunkMissing.size() + " phrases");
                }
                if ("syn:markdown-01".equals(id)) {
                    violations.addAll(validateSyntheticMarkdownChunks(texts));
                }
                boolean chunkPassed = violations.isEmpty();

                chunkReport.addProperty("chunkCount", texts.size());
                chunkReport.addProperty("maxLen", maxLen);
                chunkReport.addProperty("elapsedMs", cMs);
                chunkReport.addProperty("passed", chunkPassed);
                if (!violations.isEmpty()) {
                    chunkReport.add("violations", EvalSupport.toJsonArray(violations));
                }
                if (!chunkMissing.isEmpty()) {
                    chunkReport.add("missingPhrases", EvalSupport.toJsonArray(chunkMissing));
                }
                chunkItems.add(chunkReport);

                agg = new CategoryAgg(agg.total(), agg.passed(), agg.expectedSuccess(), agg.succeeded(),
                        agg.phraseTotal(), agg.phraseMatched(), agg.totalMs(), agg.chunked() + 1,
                        agg.chunkInvariantPassed() + (chunkPassed ? 1 : 0),
                        agg.chunkPhraseTotal() + requiredPhrases.size(),
                        agg.chunkPhraseMatched() + (requiredPhrases.size() - chunkMissing.size()),
                        agg.failures());
            }

            aggs.put(category, agg);
        }

        // ---------------- parsing report ----------------
        JsonObject parseReport = new JsonObject();
        parseReport.addProperty("suite", "parsing");
        parseReport.addProperty("generatedAt", EvalSupport.nowIso());
        parseReport.addProperty("manifest", "eval/local/manifest/parsing.json");
        JsonObject summary = new JsonObject();
        summary.addProperty("total", total);
        summary.addProperty("passed", passed);
        JsonArray catArr = new JsonArray();
        StringBuilder md = new StringBuilder();
        md.append("# Parsing evaluation\n\n");
        md.append("Generated: ").append(EvalSupport.nowIso()).append("\n\n");
        md.append("| category | total | passed | success rate | phrase recall | avg ms |\n");
        md.append("|---|---|---|---|---|---|\n");
        long totalMsAll = 0;
        for (var e : aggs.entrySet()) {
            CategoryAgg a = e.getValue();
            int ok = a.passed();
            int ph = a.phraseTotal();
            double successRate = a.expectedSuccess() == 0 ? 1.0 : (double) a.succeeded() / a.expectedSuccess();
            double recall = ph == 0 ? 1.0 : (double) a.phraseMatched() / ph;
            double avgMs = a.total() == 0 ? 0 : (double) a.totalMs() / a.total();
            totalMsAll += a.totalMs();
            JsonObject c = new JsonObject();
            c.addProperty("category", e.getKey());
            c.addProperty("total", a.total());
            c.addProperty("passed", ok);
            c.addProperty("successRate", round4(successRate));
            c.addProperty("phraseRecall", round4(recall));
            c.addProperty("avgMs", Math.round(avgMs));
            c.add("failures", EvalSupport.toJsonArray(a.failures()));
            catArr.add(c);
            md.append("| ").append(e.getKey()).append(" | ").append(a.total()).append(" | ").append(ok)
                    .append(" | ").append(EvalSupport.formatPercent(successRate)).append(" | ")
                    .append(EvalSupport.formatPercent(recall)).append(" | ").append(Math.round(avgMs))
                    .append(" |\n");
        }
        summary.add("categories", catArr);
        summary.addProperty("phraseRecall", round4(phraseTotal == 0 ? 1.0 : (double) phraseMatched / phraseTotal));
        summary.addProperty("totalElapsedMs", totalMsAll);
        parseReport.add("summary", summary);
        parseReport.add("items", toObjectArray(parseItems));
        md.append("\nPhrase recall (all items): ")
                .append(EvalSupport.formatPercent(phraseTotal == 0 ? 1.0 : (double) phraseMatched / phraseTotal))
                .append("\n\n");
        md.append("## Failures\n\n");
        for (JsonObject it : parseItems) {
            if (!it.get("passed").getAsBoolean()) {
                md.append("- `").append(EvalSupport.str(it, "id", "?"))
                        .append("` [").append(EvalSupport.str(it, "category", ""))
                        .append("]: ").append(EvalSupport.escapeMd(EvalSupport.str(it, "failReason", "")))
                        .append("\n");
            }
        }
        if (parseItems.stream().allMatch(i -> i.get("passed").getAsBoolean())) {
            md.append("_none_\n");
        }
        EvalSupport.writeReport("parsing", parseReport, md.toString());

        // ---------------- chunking report ----------------
        JsonObject chunkReport = new JsonObject();
        chunkReport.addProperty("suite", "chunking");
        chunkReport.addProperty("generatedAt", EvalSupport.nowIso());
        chunkReport.addProperty("chunkSize", CHUNK_SIZE);
        chunkReport.addProperty("chunkOverlap", CHUNK_OVERLAP);
        int chunkTotal = chunkItems.size();
        int chunkPassed = 0;
        int chunkPhraseTotal = 0;
        int chunkPhraseMatched = 0;
        JsonArray chunkCat = new JsonArray();
        StringBuilder cmd = new StringBuilder();
        cmd.append("# Chunking evaluation\n\n");
        cmd.append("Generated: ").append(EvalSupport.nowIso()).append("  \n");
        cmd.append("chunkSize=").append(CHUNK_SIZE).append(", overlap=").append(CHUNK_OVERLAP).append("\n\n");
        cmd.append("| category | chunked docs | invariants passed | phrase coverage |\n");
        cmd.append("|---|---|---|---|\n");
        for (var e : aggs.entrySet()) {
            CategoryAgg a = e.getValue();
            if (a.chunked() == 0) {
                continue;
            }
            double coverage = a.chunkPhraseTotal() == 0 ? 1.0
                    : (double) a.chunkPhraseMatched() / a.chunkPhraseTotal();
            JsonObject c = new JsonObject();
            c.addProperty("category", e.getKey());
            c.addProperty("chunked", a.chunked());
            c.addProperty("invariantPassed", a.chunkInvariantPassed());
            c.addProperty("phraseCoverage", round4(coverage));
            chunkCat.add(c);
            cmd.append("| ").append(e.getKey()).append(" | ").append(a.chunked()).append(" | ")
                    .append(a.chunkInvariantPassed()).append(" | ")
                    .append(EvalSupport.formatPercent(coverage)).append(" |\n");
            chunkPhraseTotal += a.chunkPhraseTotal();
            chunkPhraseMatched += a.chunkPhraseMatched();
        }
        for (JsonObject it : chunkItems) {
            if (it.get("passed").getAsBoolean()) {
                chunkPassed++;
            }
        }
        chunkReport.addProperty("total", chunkTotal);
        chunkReport.addProperty("passed", chunkPassed);
        chunkReport.addProperty("phraseCoverage",
                round4(chunkPhraseTotal == 0 ? 1.0 : (double) chunkPhraseMatched / chunkPhraseTotal));
        chunkReport.add("categories", chunkCat);
        chunkReport.add("items", toObjectArray(chunkItems));
        cmd.append("\n## Violations\n\n");
        boolean any = false;
        for (JsonObject it : chunkItems) {
            if (!it.get("passed").getAsBoolean()) {
                any = true;
                cmd.append("- `").append(EvalSupport.str(it, "id", "?"))
                        .append("`: ").append(EvalSupport.escapeMd(String.valueOf(it.get("violations"))))
                        .append("\n");
            }
        }
        if (!any) {
            cmd.append("_none_\n");
        }
        EvalSupport.writeReport("chunking", chunkReport, cmd.toString());

        // Harness sanity: the manifest must be readable and non-empty.
        assertTrue(total > 0, "parsing manifest must not be empty");
    }

    private static JsonArray toObjectArray(List<JsonObject> list) {
        JsonArray arr = new JsonArray();
        for (JsonObject o : list) {
            arr.add(o);
        }
        return arr;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    /** Structural checks for the synthetic markdown fixture (heading prefix, wide table grouping, fenced code). */
    private static List<String> validateSyntheticMarkdownChunks(List<String> chunks) {
        List<String> violations = new ArrayList<>();
        boolean sawTable = false;
        boolean sawCode = false;
        for (String chunk : chunks) {
            String[] lines = chunk.split("\n", -1);
            int i = 0;
            while (i < lines.length) {
                if (!isTableLine(lines[i])) {
                    i++;
                    continue;
                }
                int start = i;
                while (i < lines.length && isTableLine(lines[i])) {
                    i++;
                }
                List<String> block = new ArrayList<>();
                for (int k = start; k < i; k++) {
                    block.add(lines[k].trim());
                }
                sawTable = true;
                if (block.size() < 2) {
                    violations.add("table fragment without header+separator");
                    continue;
                }
                if (!isSeparatorRow(block.get(1))) {
                    violations.add("table fragment missing separator row");
                    continue;
                }
                int headerCols = cellCount(block.get(0));
                if (cellCount(block.get(1)) != headerCols) {
                    violations.add("table header/separator column mismatch");
                }
                for (int r = 2; r < block.size(); r++) {
                    if (cellCount(block.get(r)) != headerCols) {
                        violations.add("table data row column count mismatch in chunk");
                        break;
                    }
                }
            }
            if (chunk.contains("这不是标题")) {
                sawCode = true;
                if (!chunk.contains("def add(a, b)")) {
                    violations.add("fenced code block was split across chunks");
                }
            }
            if (chunk.contains("保留表头") && !chunk.contains("表格处理")) {
                violations.add("table chunk lost its heading prefix");
            }
        }
        if (!sawTable) {
            violations.add("no markdown table chunks produced");
        }
        if (!sawCode) {
            violations.add("fenced code block content missing from chunks");
        }
        return violations;
    }

    private static boolean isTableLine(String line) {
        String t = line.trim();
        return t.contains("|") && t.length() > 1;
    }

    private static boolean isSeparatorRow(String line) {
        String t = line.trim();
        return t.contains("|") && t.contains("-") && t.matches("[|:\\-\\s]+");
    }

    private static int cellCount(String line) {
        String t = line.trim();
        if (t.startsWith("|")) {
            t = t.substring(1);
        }
        if (t.endsWith("|") && !t.endsWith("\\|")) {
            t = t.substring(0, t.length() - 1);
        }
        int count = 1;
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) == '|' && (i == 0 || t.charAt(i - 1) != '\\')) {
                count++;
            }
        }
        return count;
    }
}
