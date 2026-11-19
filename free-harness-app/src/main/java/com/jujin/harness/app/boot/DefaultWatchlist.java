package com.jujin.harness.app.boot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 首启预置自选股（docs/first-run.md §4）。
 *
 * <p>新装且 default 账户 watchlist 为空时 seed 这 10 只；名称在运行时从
 * {@code StockInfoIndex} 解析，不在常量里重复维护。配置项
 * {@value #CONFIG_KEY}（config.json / 环境变量）可覆盖，逗号分隔。
 */
public final class DefaultWatchlist {

    public static final String CONFIG_KEY = "bootstrap.defaultWatchlist";

    /** 行业分散、覆盖主板/创业板/科创板，四个内置策略都能跑出典型结果。 */
    public static final List<String> DEFAULT_CODES = List.of(
        "600519", // 贵州茅台 白酒/消费
        "601318", // 中国平安 保险/金融
        "600036", // 招商银行 银行
        "000333", // 美的集团 家电/制造
        "002594", // 比亚迪   汽车/新能源
        "300750", // 宁德时代 电池/成长（创业板）
        "688981", // 中芯国际 半导体（科创板）
        "600276", // 恒瑞医药 医药
        "601899", // 紫金矿业 有色/资源
        "600900"  // 长江电力 公用事业/红利
    );

    private DefaultWatchlist() {}

    /**
     * 解析配置覆盖；{@code null/blank} 用默认列表。
     * 非法（非 6 位数字）、未知代码（{@code known} 非空时）丢弃并去重保序；
     * 配置项存在但全部无效时回退默认列表，避免打错一个字符导致首启无股可选。
     */
    public static List<String> resolve(String override, Set<String> known) {
        List<String> source;
        if (override != null && !override.isBlank()) {
            source = Arrays.stream(override.split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
        } else {
            source = DEFAULT_CODES;
        }
        var out = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (String code : source) {
            if (accept(code, known, seen)) out.add(code);
        }
        if (out.isEmpty() && override != null && !override.isBlank()) {
            for (String code : DEFAULT_CODES) {
                if (accept(code, known, seen)) out.add(code);
            }
        }
        return out;
    }

    private static boolean accept(String code, Set<String> known, Set<String> seen) {
        if (code == null || !code.matches("\\d{6}")) return false;
        if (known != null && !known.isEmpty() && !known.contains(code)) return false;
        return seen.add(code);
    }
}
