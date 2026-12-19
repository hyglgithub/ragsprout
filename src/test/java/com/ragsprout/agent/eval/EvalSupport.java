package com.ragsprout.agent.eval;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Shared helpers for the reproducible knowledge-base evaluation suites. */
final class EvalSupport {

    static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    private EvalSupport() {}

    static Path localRoot() {
        return Paths.get(System.getProperty("eval.local", "eval/local")).toAbsolutePath().normalize();
    }

    static Path reportsDir() {
        return Paths.get(System.getProperty("eval.reports", "eval/reports")).toAbsolutePath().normalize();
    }

    static JsonObject readJson(Path path) {
        try {
            String text = Files.readString(path, StandardCharsets.UTF_8);
            return JsonParser.parseString(text).getAsJsonObject();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read " + path, e);
        }
    }

    static void writeReport(String name, JsonObject report, String markdown) {
        try {
            Path dir = reportsDir();
            Files.createDirectories(dir);
            Files.writeString(dir.resolve(name + ".json"), GSON.toJson(report), StandardCharsets.UTF_8);
            Files.writeString(dir.resolve(name + ".md"), markdown, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot write eval report " + name, e);
        }
    }

    static String str(JsonObject obj, String key, String def) {
        JsonElement el = obj.get(key);
        return el == null || el.isJsonNull() ? def : el.getAsString();
    }

    static List<String> strList(JsonObject obj, String key) {
        List<String> out = new ArrayList<>();
        JsonElement el = obj.get(key);
        if (el != null && el.isJsonArray()) {
            for (JsonElement e : el.getAsJsonArray()) {
                if (!e.isJsonNull()) {
                    out.add(e.getAsString());
                }
            }
        }
        return out;
    }

    /** Lowercase, drop whitespace and markdown emphasis so CJK/English phrase matching is layout-agnostic. */
    static String normalize(String s) {
        if (s == null) {
            return "";
        }
        String t = s.toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (Character.isWhitespace(c) || c == '\u00a0' || c == '\u3000' || c == '\u200b'
                    || c == '\ufeff' || c == '*' || c == '`' || c == '~' || c == ',' || c == '\uff0c') {
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    static boolean containsPhrase(String normalizedText, String phrase) {
        String p = normalize(phrase);
        return !p.isEmpty() && normalizedText.contains(p);
    }

    static JsonArray toJsonArray(List<String> list) {
        JsonArray arr = new JsonArray();
        for (String s : list) {
            arr.add(s);
        }
        return arr;
    }

    static JsonArray toObjectArray(List<JsonObject> list) {
        JsonArray arr = new JsonArray();
        for (JsonObject obj : list) {
            arr.add(obj);
        }
        return arr;
    }

    static String nowIso() {
        return Instant.now().toString();
    }

    static String escapeMd(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("|", "\\|").replace("\n", " ");
    }

    static String formatPercent(double ratio) {
        return String.format(Locale.ROOT, "%.1f%%", ratio * 100.0);
    }
}
