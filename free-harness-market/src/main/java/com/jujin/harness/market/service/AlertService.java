package com.jujin.harness.market.service;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.market.StockQuote;
import com.jujin.harness.market.store.AccountStore;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 价格预警 — 账户域存储（原全局 {@code alerts.json}）。
 *
 * <p>与自选同库（{@code account_alerts} 表），工具面已并入自选（watchlist_*）；
 * REST {@code /api/portfolio/alerts} 仍保留，语义等价于缺省账户。
 *
 * <p>无账户上下文的调用方（诊断闭环、定时检查）使用缺省账户：
 * 这些预警是系统为失效条件建的可观测点，不是用户自选偏好。
 *
 * <p>迁移：首次启动若存在旧 {@code alerts.json}，逐条写入 default 账户后改名为
 * {@code alerts.json.bak-migrated}（幂等；失败保留原文件）。
 */
public final class AlertService {

    private static final Logger LOG = LoggerFactory.getLogger(AlertService.class);

    public record Alert(String code, String name, BigDecimal targetPrice,
                        String direction, boolean triggered) {}

    /** 行情取数口（单测注入；生产为 QuoteService::snapshot）。 */
    public interface QuoteLookup {
        StockQuote snapshot(String code) throws Exception;
    }

    private final AccountStore accounts;

    @com.jujin.freeway.ioc.annotation.Inject
    public AlertService(@com.jujin.freeway.ioc.annotation.Inject("dataRoot") Path baseDir,
                        AccountStore accounts) {
        this.accounts = accounts;
        migrateLegacy(baseDir.resolve("alerts.json"));
    }

    // ── 缺省账户兼容面（REST / 诊断闭环）──────────────────────

    public List<Alert> list() { return list(AccountStore.DEFAULT_ID); }

    public List<Alert> list(String accountId) {
        var out = new ArrayList<Alert>();
        for (var a : accounts.alerts(accountId)) {
            out.add(new Alert(a.code(), a.name(), a.target(), a.direction(), a.triggered()));
        }
        return out;
    }

    public void add(String code, String name, BigDecimal targetPrice, String direction) {
        add(AccountStore.DEFAULT_ID, code, name, targetPrice, direction);
    }

    public void add(String accountId, String code, String name,
                    BigDecimal targetPrice, String direction) {
        accounts.alertSet(accountId, code, name, targetPrice, direction);
    }

    public void remove(String code) { remove(AccountStore.DEFAULT_ID, code); }

    public void remove(String accountId, String code) {
        accounts.alertRemove(accountId, code);
    }

    // ── 定时检查（所有账户）──────────────────────────────────

    public List<Alert> check(QuoteService quoteService) {
        return check((QuoteLookup) quoteService::snapshot);
    }

    /**
     * 检查全部账户的未触发预警；命中即写回 triggered 并返回本次触发项。
     * 行情拉取不在 DB 事务里（每条最长 ~500ms），避免冻结 UI 的增删。
     */
    public List<Alert> check(QuoteLookup quotes) {
        var triggered = new ArrayList<Alert>();
        for (var account : accounts.accounts()) {
            for (var a : accounts.alerts(account.id())) {
                if (a.triggered()) continue;
                try {
                    StockQuote q = quotes.snapshot(a.code());
                    if (q == null || q.curPrice() == null) continue;
                    BigDecimal price = q.curPrice();
                    boolean hit = "above".equals(a.direction())
                        ? price.compareTo(a.target()) >= 0
                        : price.compareTo(a.target()) <= 0;
                    if (hit) {
                        accounts.alertMarkTriggered(account.id(), a.code());
                        triggered.add(new Alert(a.code(), a.name(), a.target(),
                            a.direction(), true));
                    }
                } catch (Exception e) {
                    LOG.warn("Failed to check alert for {}: {}", a.code(), e.getMessage());
                }
            }
        }
        return triggered;
    }

    // ── 迁移 ─────────────────────────────────────────────────

    private void migrateLegacy(Path file) {
        if (accounts == null || !Files.isRegularFile(file)) return;
        try {
            String json = Files.readString(file);
            JsonArray arr = JsonUtils.parseArray(json);
            // 旧 alerts.json 没有账户/时间语义，同 code 多条不同目标无法判断哪条可信；
            // 不能简单 last-win（000538 的 46/27 就是这样留下错误 27）。
            var ambiguous = new java.util.HashSet<String>();
            var byCode = new java.util.LinkedHashMap<String, java.util.Set<String>>();
            for (int i = 0; i < arr.size(); i++) {
                JsonObject a = arr.getObject(i);
                if (a == null) continue;
                String code = a.getString("code");
                String target = a.getString("target");
                if (code == null || target == null) continue;
                byCode.computeIfAbsent(code, k -> new java.util.LinkedHashSet<>())
                    .add(new BigDecimal(target).stripTrailingZeros().toPlainString());
            }
            for (var e : byCode.entrySet())
                if (e.getValue().size() > 1) ambiguous.add(e.getKey());
            int migrated = 0;
            var done = new java.util.HashSet<String>();
            for (int i = 0; i < arr.size(); i++) {
                JsonObject a = arr.getObject(i);
                if (a == null) continue;
                String code = a.getString("code");
                String target = a.getString("target");
                if (code == null || target == null || ambiguous.contains(code)) continue;
                if (!done.add(code)) continue; // 同 code 同目标只迁移一次
                accounts.alertSet(AccountStore.DEFAULT_ID, code, a.getString("name"),
                    new BigDecimal(target), a.getString("direction"));
                if (Boolean.TRUE.equals(a.get("triggered"))) {
                    accounts.alertMarkTriggered(AccountStore.DEFAULT_ID, code);
                }
                migrated++;
            }
            if (!ambiguous.isEmpty()) {
                LOG.warn("AlertService: 跳过 {} 个旧预警歧义代码（同 code 多目标）: {}",
                    ambiguous.size(), ambiguous);
            }
            Files.move(file, file.resolveSibling(file.getFileName() + ".bak-migrated"),
                StandardCopyOption.REPLACE_EXISTING);
            LOG.info("AlertService: 迁移 {} 条旧预警到 default 账户", migrated);
        } catch (Exception e) {
            LOG.warn("AlertService: 旧 alerts.json 迁移失败（保留原文件）: {}", e.getMessage());
        }
    }
}
