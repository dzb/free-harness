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

    public AlertService(@Inject("appDir") Path baseDir) {
        this.file = baseDir.resolve("alerts.json");
        load();
    }

    public void add(String code, String name, BigDecimal targetPrice, String direction) {
        alerts.add(new Alert(code, name, targetPrice, direction, false));
        save();
    }

    public List<Alert> list() { return List.copyOf(alerts); }

    public void remove(String code) {
        alerts.removeIf(a -> a.code().equals(code));
        save();
    }

    /** Check alerts against current quotes. Returns triggered alerts. */
    public List<Alert> check(TencentQuoteClient quoteClient) {
        List<Alert> triggered = new ArrayList<>();
        var toRemove = new ArrayList<Alert>();
        for (Alert a : alerts) {
            if (a.triggered()) continue;
            try {
                var q = quoteClient.fetchOne(StockIdentity.of(a.code(), Market.detect(a.code())));
                if (q == null || q.curPrice() == null) continue;
                BigDecimal price = q.curPrice();
                boolean hit = "above".equals(a.direction())
                    ? price.compareTo(a.targetPrice()) >= 0
                    : price.compareTo(a.targetPrice()) <= 0;
                if (hit) {
                    var triggeredAlert = new Alert(a.code(), a.name(), a.targetPrice(),
                        a.direction(), true);
                    alerts.remove(a);
                    alerts.add(triggeredAlert);
                    triggered.add(triggeredAlert);
                }
            } catch (Exception e) {
                LOG.warn("Failed to check alert for {}: {}", a.code(), e.getMessage());
            }
        }
        if (!triggered.isEmpty()) save();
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
            Files.writeString(file, JsonUtils.stringify(list));
        } catch (IOException ignored) {}
    }
}
