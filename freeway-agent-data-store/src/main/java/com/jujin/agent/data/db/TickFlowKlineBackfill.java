package com.jujin.agent.data.db;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.TickFlowClient;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * TickFlow K线回填工具 — 用 TickFlow 补充浅股(不足400根)的历史K线。
 *
 * <p>扫描 KlineStore CN 目录，对不足 400 根K线的股票，
 * 从 TickFlow 拉取最多 1000 根日K线并写入 KlineStore 二进制格式。
 */
public final class TickFlowKlineBackfill {

    private static final Logger LOG = LoggerFactory.getLogger(TickFlowKlineBackfill.class);
    private static final int RECORD_SIZE = 56;
    private static final int MIN_BARS = 400;

    private final TickFlowClient client;
    private final Path klineDir;

    @Inject
    public TickFlowKlineBackfill(TickFlowClient client) {
        this.client = client;
        this.klineDir = Path.of(System.getProperty("user.home"),
            ".freeway-agent", "market", "kline", "CN");
    }

    /** 找出所有不足 400 根K线的股票。 */
    public List<String> findShallowStocks() {
        var shallow = new ArrayList<String>();
        try (var files = Files.list(klineDir)) {
            files.filter(f -> f.toString().endsWith(".bin") && !f.toString().contains("_"))
                .forEach(f -> {
                    try {
                        long bytes = Files.size(f);
                        int bars = (int) (bytes / RECORD_SIZE);
                        if (bars < MIN_BARS) {
                            var name = f.getFileName().toString();
                            shallow.add(name.substring(0, name.length() - 4));
                        }
                    } catch (Exception e) { /* skip */ }
                });
        } catch (Exception e) {
            LOG.warn("Failed to scan kline dir: {}", e.getMessage());
        }
        return shallow;
    }

    /** 回填一只股票 — 从 TickFlow 拉数据并写入 KlineStore。 */
    public boolean backfill(String code) {
        try {
            var symbol = toTickFlowSymbol(code);
            var tickBars = client.klines(symbol, 1000);
            if (tickBars.isEmpty()) {
                LOG.info("TickFlow no data for {}", code);
                return false;
            }

            var file = klineDir.resolve(code + ".bin");
            var buf = ByteBuffer.allocate(tickBars.size() * RECORD_SIZE);
            buf.order(ByteOrder.BIG_ENDIAN); // Java default

            for (var bar : tickBars) {
                buf.putInt((int) bar.date().toEpochDay());
                buf.putDouble(bar.open().doubleValue());
                buf.putDouble(bar.high().doubleValue());
                buf.putDouble(bar.low().doubleValue());
                buf.putDouble(bar.close().doubleValue());
                buf.putLong(bar.volume());
                buf.putDouble(0.0); // amount
                buf.putFloat(0f);   // reserved
            }
            buf.flip();

            Files.createDirectories(file.getParent());
            try (var ch = java.nio.channels.FileChannel.open(file,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.WRITE,
                    java.nio.file.StandardOpenOption.TRUNCATE_EXISTING)) {
                ch.write(buf);
            }

            var first = tickBars.get(0);
            var last = tickBars.get(tickBars.size() - 1);
            LOG.info("Backfilled {}: {} bars, {}~{}", code, tickBars.size(),
                first.date(), last.date());
            return true;
        } catch (Exception e) {
            LOG.warn("Backfill failed for {}: {}", code, e.getMessage());
            return false;
        }
    }

    /** 批量回填所有浅股。 */
    public int backfillAll() {
        var codes = findShallowStocks();
        LOG.info("Found {} shallow stocks to backfill", codes.size());
        int ok = 0;
        for (String code : codes) {
            if (backfill(code)) ok++;
            try { Thread.sleep(100); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        LOG.info("Backfill complete: {}/{} succeeded", ok, codes.size());
        return ok;
    }

    // ── 工具 ──

    private static String toTickFlowSymbol(String code) {
        if (code.startsWith("6") || code.startsWith("9")) return code + ".SH";
        if (code.startsWith("0") || code.startsWith("3")) return code + ".SZ";
        if (code.startsWith("8") || code.startsWith("4")) return code + ".BJ";
        return code;
    }
}
