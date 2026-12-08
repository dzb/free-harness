package com.jujin.harness.infra.document;

import java.util.ArrayList;
import java.util.List;

/**
 * 文档分块器 — 段落优先、超长段落按句/窗口切，带少量重叠。
 *
 * <p>RAG 的检索质量首先取决于块边界：固定字符窗口会把一句结论切成两半。
 * 这里优先按空行分段；单段超过上限才降级到句子/固定窗口。
 *
 * <p>纯函数、无语言模型依赖；CJK 与英文共用同一套上限（字符不是 token）。
 */
public final class TextChunker {

    public static final int DEFAULT_CHUNK_CHARS = 900;
    public static final int DEFAULT_OVERLAP_CHARS = 120;
    public static final int DEFAULT_MAX_CHUNKS = 200;

    private final int chunkChars;
    private final int overlapChars;
    private final int maxChunks;

    public TextChunker() {
        this(DEFAULT_CHUNK_CHARS, DEFAULT_OVERLAP_CHARS, DEFAULT_MAX_CHUNKS);
    }

    public TextChunker(int chunkChars, int overlapChars, int maxChunks) {
        this.chunkChars = Math.max(200, chunkChars);
        this.overlapChars = Math.max(0, Math.min(overlapChars, this.chunkChars / 2));
        this.maxChunks = Math.max(1, maxChunks);
    }

    public List<String> chunk(String text) {
        if (text == null) return List.of();
        String normalized = text.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (normalized.isEmpty()) return List.of();
        var paragraphs = splitParagraphs(normalized);
        var out = new ArrayList<String>();
        var current = new StringBuilder();

        for (String para : paragraphs) {
            if (para.isBlank()) continue;
            if (para.length() > chunkChars) {
                flush(out, current);
                splitLongParagraph(para, out);
                continue;
            }
            if (current.length() > 0 && current.length() + 2 + para.length() > chunkChars) {
                String prev = current.toString();
                flush(out, current);
                String overlap = tail(prev, overlapChars);
                if (!overlap.isBlank()) current.append(overlap);
                // 重叠后若放不下整段，宁可丢重叠也不能超块上限
                if (current.length() + 2 + para.length() > chunkChars) current.setLength(0);
            }
            if (current.length() > 0) current.append("\n\n");
            current.append(para);
            if (out.size() >= maxChunks) break;
        }
        flush(out, current);
        return out.size() > maxChunks ? List.copyOf(out.subList(0, maxChunks)) : List.copyOf(out);
    }

    private void splitLongParagraph(String para, List<String> out) {
        int start = 0;
        while (start < para.length() && out.size() < maxChunks) {
            int end = Math.min(para.length(), start + chunkChars);
            if (end < para.length()) {
                // 尽量在句末/换行处收口，避免把结论切成半句
                int sentence = lastSentenceBoundary(para, start + chunkChars / 2, end);
                if (sentence > start) end = sentence;
            }
            out.add(para.substring(start, end).strip());
            if (end >= para.length()) break;
            start = Math.max(start + 1, end - overlapChars);
            // 重叠从词边界开始，避免半词
            while (start < para.length() && start < end
                && !isBoundary(para.charAt(start - 1)) && start < end - overlapChars + 40) {
                start++;
            }
        }
    }

    private static int lastSentenceBoundary(String s, int from, int to) {
        int best = -1;
        for (int i = Math.min(to, s.length()) - 1; i >= from; i--) {
            char c = s.charAt(i);
            if (c == '。' || c == '！' || c == '？' || c == '!' || c == '?' || c == '\n'
                || c == '.' || c == ';' || c == '；') {
                best = i + 1;
                break;
            }
        }
        return best;
    }

    private static boolean isBoundary(char c) {
        return Character.isWhitespace(c) || c == '。' || c == '，' || c == '！'
            || c == '？' || c == ';' || c == '；' || c == ',' || c == '.';
    }

    private static List<String> splitParagraphs(String text) {
        var out = new ArrayList<String>();
        for (String p : text.split("\n{2,}")) {
            String s = p.strip();
            if (!s.isEmpty()) out.add(s);
        }
        if (out.isEmpty()) out.add(text);
        return out;
    }

    private static void flush(List<String> out, StringBuilder current) {
        if (current.length() == 0) return;
        String s = current.toString().strip();
        if (!s.isEmpty()) out.add(s);
        current.setLength(0);
    }

    private static String tail(String s, int max) {
        if (max <= 0 || s.length() <= max) return max <= 0 ? "" : s;
        return s.substring(s.length() - max);
    }
}
