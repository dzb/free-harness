package com.jujin.harness.data.service;

import com.jujin.harness.data.client.TencentQuoteClient;
import com.jujin.harness.data.Market;
import com.jujin.harness.data.StockIdentity;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * Simple price alert system. Alerts are checked during scheduled data collection.
 * When triggered, notifications are published via EventBus.
 */
public final class AlertService {

    private static final Logger LOG = LoggerFactory.getLogger(AlertService.class);

    public record Alert(String code, String name, BigDecimal targetPrice,
                        String direction, boolean triggered) {}

    private final List<Alert> alerts = new CopyOnWriteArrayList<>();
    private final Path file;
    /** 组合操作（remove+add+save、load+save）与文件写的互斥域 — COWList 只保证单操作原子。 */
    private final Object lock = new Object();

    public AlertService(@Inject("appDir") Path baseDir) {
        this.file = baseDir.resolve("alerts.json");
        load();
    }

    public void add(String code, String name, BigDecimal targetPrice, String direction) {
        synchronized (lock) {
            alerts.add(new Alert(code, name, targetPrice, direction, false));
            save();
        }
    }

    public List<Alert> list() { return List.copyOf(alerts); }

    public void remove(String code) {
        synchronized (lock) {
            alerts.removeIf(a -> a.code().equals(code));
            save();
        }
    }

    /** Check alerts against current quotes. Returns triggered alerts. */
    public List<Alert> check(TencentQuoteClient quoteClient) {
        var triggered = new ArrayList<Alert>();
        // 快照在锁内; 行情拉取(每条最长 ~500ms)在锁外 — 小时轮询不再冻结 UI 的 add/remove。
        var snapshot = list();
        var updates = new ArrayList<Alert>();
        for (Alert a : snapshot) {
            if (a.triggered()) continue;
            try {
                var q = quoteClient.fetchOne(StockIdentity.of(a.code(), Market.detect(a.code())));
                if (q == null || q.curPrice() == null) continue;
                BigDecimal price = q.curPrice();
                boolean hit = "above".equals(a.direction())
                    ? price.compareTo(a.targetPrice()) >= 0
                    : price.compareTo(a.targetPrice()) <= 0;
                if (hit) updates.add(new Alert(a.code(), a.name(), a.targetPrice(),
                    a.direction(), true));
            } catch (Exception e) {
                LOG.warn("Failed to check alert for {}: {}", a.code(), e.getMessage());
            }
        }
        if (!updates.isEmpty()) {
            synchronized (lock) {
                for (Alert u : updates) {
                    alerts.removeIf(x -> x.code().equals(u.code()));
                    alerts.add(u);
                }
                triggered.addAll(updates);
                save();
            }
        }
        return triggered;
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            String json = Files.readString(file);
            JsonArray arr = JsonUtils.parseArray(json);
            for (int i = 0; i < arr.size(); i++) {
                JsonObject a = arr.getObject(i);
                alerts.add(new Alert(a.getString("code"), a.getString("name"),
                    new BigDecimal(a.getString("target")), a.getString("direction"),
                    Boolean.TRUE.equals(a.get("triggered"))));
            }
        } catch (Exception e) {
            LOG.warn("Failed to load alerts: {}", e.getMessage());
        }
    }

    private void save() {
        try {
            var list = new ArrayList<Map<String, Object>>();
            for (var a : alerts) {
                list.add(Map.of("code", a.code(), "name", a.name(),
                    "target", a.targetPrice().toString(), "direction", a.direction(),
                    "triggered", a.triggered()));
            }
            // temp + rename 原子替换 — 并发窗口读者恒见完整文件（审计 F-31 撕裂丢告警）
            var tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, JsonUtils.stringify(list));
            try {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {}
    }
}
