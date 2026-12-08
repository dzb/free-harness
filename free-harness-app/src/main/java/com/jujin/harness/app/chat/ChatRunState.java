package com.jujin.harness.app.chat;

import com.jujin.harness.market.Market;
import com.jujin.harness.market.store.CachedDataReader;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * chat 运行绑定的可持久化投影。
 *
 * <p>{@code Ability.Bindings} 里既有简单值（code/market/account/userId），也有运行期
 * 对象（{@code DataFetchSnapshot}）。审批挂起落盘时只保留简单值；重启续跑时用 code
 * 重建一个**新的**快照（旧快照本来也不可跨进程复用）。
 *
 * <p>宁可重建也不序列化对象：快照是「本次运行的数据读取缓存」，不是用户状态；
 * 丢缓存只会多取一次数据，不会改变结论。
 */
final class ChatRunState {

    private static final Logger LOG = LoggerFactory.getLogger(ChatRunState.class);

    private ChatRunState() {
    }

    /** 只保留 JSON 简单值；Market 存名字。无法安全序列化的对象（如快照）直接丢弃。 */
    static Map<String, Object> serialize(Map<String, Object> run) {
        var out = new LinkedHashMap<String, Object>();
        if (run == null) return out;
        for (var e : run.entrySet()) {
            Object v = e.getValue();
            if (v == null) continue;
            if (v instanceof String || v instanceof Number || v instanceof Boolean) {
                out.put(e.getKey(), v);
            } else if (v instanceof Market m) {
                out.put(e.getKey(), m.name());
            } else if (v instanceof Enum<?> en) {
                out.put(e.getKey(), en.name());
            } else {
                LOG.debug("运行绑定 {} 不可持久化（{}）— 续跑时丢弃", e.getKey(),
                    v.getClass().getSimpleName());
            }
        }
        return out;
    }

    /**
     * 反序列化运行绑定，并按 code 重建数据快照。
     *
     * @param dataStore 可为 null（测试/未初始化）——此时不建快照，工具按无快照降级
     */
    static Map<String, Object> restore(Map<String, Object> saved, CachedDataReader dataStore) {
        var run = new LinkedHashMap<String, Object>();
        if (saved != null) run.putAll(saved);

        Market market = Market.CN;
        Object rawMarket = run.get("market");
        if (rawMarket instanceof Market m) {
            market = m;
        } else if (rawMarket instanceof String s && !s.isBlank()) {
            try { market = Market.valueOf(s.strip().toUpperCase(java.util.Locale.ROOT)); }
            catch (IllegalArgumentException ignored) { market = Market.CN; }
        }
        run.put("market", market);

        String code = run.get("code") instanceof String s && !s.isBlank() ? s : null;
        if (code != null && dataStore != null) {
            try {
                run.put("session", dataStore.newSession(code, market, null));
            } catch (Exception e) {
                LOG.debug("续跑时重建数据快照失败（{}）— 工具将按无快照降级: {}",
                    code, e.getMessage());
            }
        }
        return run;
    }
}
