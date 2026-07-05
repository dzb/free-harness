package com.jujin.agent.data;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Fetches listed-company announcements from 巨潮资讯 (cninfo.com.cn),
 * the official disclosure platform designated by CSRC.
 *
 * <p>Zero auth required. Returns structured announcement records with
 * title, date, type, and PDF download URL.
 */
public final class CninfoClient {

    private static final String QUERY_URL =
        "https://www.cninfo.com.cn/new/hisAnnouncement/query";
    private static final String PDF_BASE =
        "https://static.cninfo.com.cn/";
    private static final Logger LOG = LoggerFactory.getLogger(CninfoClient.class);
    private static final DateTimeFormatter DTF = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final HttpClient http;

    public CninfoClient() {
        this.http = DataUtils.HTTP;
    }

    /** A single announcement record. */
    public record Announcement(
        String id,
        String secCode,
        String secName,
        String title,
        String typeName,
        LocalDate date,
        String pdfUrl
    ) {}

    /**
     * Fetch recent announcements for a given A-share stock code.
     *
     * @param code  A-share stock code, e.g. "600519" or "000001"
     * @param limit max results (max 30 per page)
     * @return list of announcements, newest first
     */
    public List<Announcement> fetch(String code, int limit) throws IOException, InterruptedException {
        String plate = code.startsWith("6") ? "sse" : "szse";
        String column = plate;

        String body = "pageNum=1"
            + "&pageSize=" + limit
            + "&column=" + column
            + "&tabName=fulltext"
            + "&plate=" + plate
            + "&stock=" + URLEncoder.encode(code, StandardCharsets.UTF_8)
            + "&searchkey="
            + "&secid="
            + "&category="
            + "&trade="
            + "&seDate="
            + "&sortName="
            + "&sortType="
            + "&isHLtitle=true";

        var req = HttpRequest.newBuilder()
            .uri(URI.create(QUERY_URL))
            .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://www.cninfo.com.cn/")
            .timeout(Duration.ofSeconds(15))
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build();

        var resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (resp.statusCode() != 200) {
            LOG.warn("Cninfo query returned {}", resp.statusCode());
            return List.of();
        }
        return parse(resp.body());
    }

    private List<Announcement> parse(String raw) {
        var results = new ArrayList<Announcement>();
        try {
            JsonObject root = JsonUtils.parseObject(raw);
            if (root == null) return results;
            JsonArray arr = root.getArray("announcements");
            if (arr == null || arr.isEmpty()) return results;

            for (int i = 0; i < arr.size(); i++) {
                JsonObject r = arr.getObject(i);
                if (r == null) continue;
                String id = r.getString("announcementId");
                String secCode = r.getString("secCode");
                String secName = r.getString("secName");
                String title = r.getString("announcementTitle");
                String typeName = r.getString("announcementTypeName");
                String adjunctUrl = r.getString("adjunctUrl");
                String timeStr = r.getString("announcementTime");

                LocalDate date = parseDate(timeStr);
                String pdfUrl = adjunctUrl != null && !adjunctUrl.isBlank()
                    ? PDF_BASE + adjunctUrl : null;

                results.add(new Announcement(id, secCode, secName,
                    title != null ? title : "",
                    typeName != null ? typeName : "",
                    date, pdfUrl));
            }
        } catch (Exception e) {
            LOG.warn("Failed to parse cninfo response: {}", e.getMessage());
        }
        return results;
    }

    /** Format announcements as LLM-friendly text block. */
    public static String format(List<Announcement> announcements) {
        if (announcements == null || announcements.isEmpty())
            return "暂无近期上市公司公告。";
        var sb = new StringBuilder("=== 巨潮资讯公告 (最近" + announcements.size() + "条) ===\n");
        for (var a : announcements) {
            sb.append("[").append(a.typeName()).append("] ")
              .append(a.title());
            if (a.date() != null) sb.append(" (").append(a.date()).append(")");
            if (a.pdfUrl() != null) sb.append("\n  PDF: ").append(a.pdfUrl());
            sb.append("\n");
        }
        return sb.toString();
    }

    private static LocalDate parseDate(String ts) {
        if (ts == null || ts.isBlank()) return null;
        try {
            long epoch = Long.parseLong(ts);
            return java.time.Instant.ofEpochMilli(epoch)
                .atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate();
        } catch (NumberFormatException e) {
            // fallback: try yyyy-MM-dd format
            try { return LocalDate.parse(ts.substring(0, 10), DTF); }
            catch (Exception ex) { return null; }
        }
    }
}
