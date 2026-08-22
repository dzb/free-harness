package com.jujin.agent.data.client;

import com.jujin.agent.data.http.AgentHttpClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.URI;
import java.time.Duration;
import java.util.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 新浪财报三表 — 资产负债表/利润表/现金流量表。
 *
 * <p>来源 quotes.sina.cn，零鉴权，速度快于 Infoway。
 * 作为东财 RPT 报表的备份数据源，用于补填 ROE/利润率字段。
 *
 * <p>API: CompanyFinanceService.getFinanceReport2022
 */
public final class SinaFinancialClient {

    private static final String URL =
        "https://quotes.sina.cn/cn/api/openapi.php/CompanyFinanceService.getFinanceReport2022";

    private final com.jujin.agent.data.http.AgentHttpClient http;

    @com.jujin.freeway.ioc.annotation.Inject
    public SinaFinancialClient(com.jujin.agent.data.http.AgentHttpClient http) {
        this.http = http;
    }

    /** 报告类型 */
    public enum ReportType { FZB("fzb"), LRB("lrb"), LLB("llb");
        final String src; ReportType(String s) { src = s; }
    }

    /** 新浪原始返回 — 按报告期分组的科目列表。 */
    public record SinaReport(String period, Map<String, String> items) {}

    /**
     * 拉取财报三表之一。
     * @param code 6位代码
     * @param type 报告类型
     * @param num  最近 N 期（默认 8）
     */
    public List<SinaReport> fetch(String code, ReportType type, int num)
            throws IOException, InterruptedException {
        String prefix = code.startsWith("6") ? "sh" : "sz";
        String u = URL + "?paperCode=" + prefix + code
            + "&source=" + type.src + "&type=0&page=1&num=" + num;
        var req = HttpRequest.newBuilder().uri(URI.create(u))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", "Mozilla/5.0")
            .GET().build();
        var resp = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) return List.of();
        return parseReports(JsonUtils.parseObject(resp.body()));
    }

    private static List<SinaReport> parseReports(JsonObject root) {
        if (root == null) return List.of();
        var result = root.getObject("result");
        if (result == null) return List.of();
        var data = result.getObject("data");
        if (data == null) return List.of();
        var reportList = data.get("report_list");
        if (reportList == null || !(reportList instanceof com.jujin.freeway.commons.json.JsonObject rl))
            return List.of();

        var reports = new ArrayList<SinaReport>();
        // 新浪结构: report_list 的 key 是报告期（如 "20260331"），value 是 {data: [...]}
        for (String period : sortedPeriods(rl.keySet())) {
            var obj = rl.getObject(period);
            if (obj == null) continue;
            var items = obj.get("data");
            if (items == null || !(items instanceof com.jujin.freeway.commons.json.JsonArray arr))
                continue;

            var map = new LinkedHashMap<String, String>();
            for (int i = 0; i < arr.size(); i++) {
                var it = arr.getObject(i);
                if (it == null) continue;
                String title = it.getString("item_title");
                String value = it.getString("item_value");
                if (title != null && value != null) map.put(title, value);
            }
            String pd = period.length() >= 8
                ? period.substring(0, 4) + "-" + period.substring(4, 6) + "-" + period.substring(6, 8)
                : period;
            reports.add(new SinaReport(pd, map));
        }
        return reports;
    }

    private static List<String> sortedPeriods(Collection<String> keys) {
        var list = new ArrayList<>(keys);
        list.sort(Comparator.reverseOrder());
        return list;
    }
}
