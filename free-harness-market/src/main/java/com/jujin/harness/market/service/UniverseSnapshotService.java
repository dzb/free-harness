package com.jujin.harness.market.service;

import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.harness.market.TimeUtils;
import com.jujin.harness.market.store.UniverseHistoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.LinkedHashMap;

/**
 * 宇宙快照服务 — 把"当前可见的股票 + 名称"落到 {@link UniverseHistoryStore}。
 *
 * <p>调度在盘前/收盘采集后各跑一次；同日覆盖写，幂等。历史回测的
 * {@link UniverseCoverage} 由同一存储计算，避免"采集说覆盖、回测不知道"。
 */
public final class UniverseSnapshotService {

    private static final Logger LOG = LoggerFactory.getLogger(UniverseSnapshotService.class);

    private final StockInfoIndex index;
    private final UniverseHistoryStore history;

    @Inject
    public UniverseSnapshotService(StockInfoIndex index, UniverseHistoryStore history) {
        this.index = index;
        this.history = history;
    }

    /** 快照今天（CN 日期）。失败只告警，不影响采集任务。 */
    public int snapshotNow() {
        return snapshot(TimeUtils.nowCn());
    }

    public int snapshot(LocalDate date) {
        try {
            index.ensureLoaded();
            var names = new LinkedHashMap<String, String>();
            for (String code : index.allCnCodes()) {
                var identity = index.getIdentity(code);
                if (identity != null && identity.name() != null && !identity.name().isBlank()) {
                    names.put(code, identity.name());
                }
            }
            if (names.isEmpty()) {
                LOG.warn("UniverseHistory snapshot skipped: stock index empty");
                return 0;
            }
            return history.snapshot(date, names);
        } catch (Exception e) {
            LOG.warn("UniverseHistory snapshot failed for {}: {}", date, e.getMessage());
            return 0;
        }
    }

    public UniverseCoverage coverage(LocalDate start, LocalDate end) {
        try {
            return history.coverage(start, end);
        } catch (Exception e) {
            LOG.warn("UniverseHistory coverage failed: {}", e.getMessage());
            return UniverseCoverage.UNKNOWN;
        }
    }
}
