package com.jujin.harness.market.minute;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalTime;

/**
 * 一根分钟 K 线（不复权；腾讯 {@code mkline} 与日线 qfq 不混用）。
 *
 * <p>腾讯原始字段顺序为 {@code time, open, close, high, low, volume, {}, turnover}，
 * 解析时已归一为 open/high/low/close 的标准顺序。
 *
 * @param date        交易日
 * @param time        分钟收线时刻（如 09:35 表示 09:30–09:35）
 * @param open        开盘价
 * @param high        最高价
 * @param low         最低价
 * @param close       收盘价
 * @param volume      成交量（手）
 * @param turnoverPct 换手率（百分数：腾讯第 8 字段 ÷100；缺失为 0）
 */
public record MinuteBar(
    LocalDate date,
    LocalTime time,
    BigDecimal open,
    BigDecimal high,
    BigDecimal low,
    BigDecimal close,
    long volume,
    double turnoverPct
) {

    /** 分钟标识（{@code HHmm}）— 存储/比较用。 */
    public int hhmm() {
        return time.getHour() * 100 + time.getMinute();
    }

    /** 当日是否收盘分钟（15:00）— 用于区分"尾盘一笔"与全天走势。 */
    public boolean closingBar() {
        return time.getHour() == 15 && time.getMinute() == 0;
    }
}
