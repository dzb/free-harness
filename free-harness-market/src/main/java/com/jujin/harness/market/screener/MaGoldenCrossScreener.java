package com.jujin.harness.market.screener;

import com.jujin.harness.market.client.BaiduKLineClient.BaiduKLine;
import com.jujin.harness.market.client.BaiduKLineClient;
import com.jujin.harness.market.GlobalQuote;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Screener that detects MA golden cross (short MA crosses above long MA).
 * Uses Baidu's pre-computed MA5/MA10/MA20 to avoid client-side calculation.
 */
public final class MaGoldenCrossScreener implements StockScreener {

    private static final org.slf4j.Logger LOG =
        org.slf4j.LoggerFactory.getLogger(MaGoldenCrossScreener.class);

    private final BaiduKLineClient baidu;

    public MaGoldenCrossScreener(BaiduKLineClient baidu) {
        this.baidu = Objects.requireNonNull(baidu, "baidu");
    }

    @Override
    public String name() { return "MA Golden Cross"; }

    @Override
    public List<ScoringSignal> screen(List<GlobalQuote> quotes) {
        List<ScoringSignal> results = new ArrayList<>();
        for (var q : quotes) {
            try {
                List<BaiduKLine> bars = baidu.fetchRecent(q.code(), 30);
                if (bars.size() < 21) continue;
                checkCross("MA5↑MA20", bars, b -> b.ma5(), b -> b.ma20(), q.code())
                    .ifPresent(results::add);
                checkCross("MA5↑MA10", bars, b -> b.ma5(), b -> b.ma10(), q.code())
                    .ifPresent(results::add);
                checkCross("MA10↑MA20", bars, b -> b.ma10(), b -> b.ma20(), q.code())
                    .ifPresent(results::add);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return results;
            } catch (IOException ignored) {}
            catch (RuntimeException e) {
                // Baidu 解析畸形 HTML 抛 IllegalArgumentException（非受检）— 不能让它逃逸到 HTTP handler 造成 500
                LOG.warn("MA golden cross screening failed for {}: {}", q.code(), e.getMessage());
            }
        }
        return results;
    }

    private Optional<ScoringSignal> checkCross(String label, List<BaiduKLine> bars,
            java.util.function.Function<BaiduKLine, BigDecimal> fast,
            java.util.function.Function<BaiduKLine, BigDecimal> slow, String code) {
        var prev = bars.get(bars.size() - 2);
        var curr = bars.get(bars.size() - 1);
        BigDecimal pf = fast.apply(prev), ps = slow.apply(prev);
        BigDecimal cf = fast.apply(curr), cs = slow.apply(curr);
        if (pf == null || ps == null || cf == null || cs == null) return Optional.empty();

        if (pf.compareTo(ps) <= 0 && cf.compareTo(cs) > 0) {
            // Calculate score based on separation magnitude
            BigDecimal sep = cf.subtract(cs).divide(cs, 4, RoundingMode.HALF_UP)
                .multiply(BigDecimal.valueOf(100));
            int score = Math.min(100, Math.max(30, sep.intValue() * 2 + 50));
            return Optional.of(new ScoringSignal(code, name(),
                BigDecimal.valueOf(score),
                label + " golden cross on " + curr.date(), curr.date()));
        }
        return Optional.empty();
    }
}
