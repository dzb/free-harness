package com.jujin.harness.data.service;

import com.jujin.harness.data.Market;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/** Persistent watchlist store — reads/writes JSON files per market. */
public final class WatchlistStore {

    private static final Logger LOG = LoggerFactory.getLogger(WatchlistStore.class);
    private final Path dir;

    /** 串行化读写，避免并发 load/save 交错写坏 JSON 或丢更新。 */
    private final Object lock = new Object();

    public WatchlistStore(@Inject("appDir") Path baseDir) {
        this.dir = baseDir.resolve("store/watchlist");
        try { Files.createDirectories(dir); } catch (IOException ignored) {}
    }

    public Set<String> load(Market market) {
        Path file = dir.resolve(market.name().toLowerCase() + ".json");
        synchronized (lock) {
        if (!Files.exists(file)) {
            Set<String> defaults = defaultWatchlist(market);
            save(market, defaults); // seed on first access
            return defaults;
        }
        try {
            String json = Files.readString(file);
            JsonObject obj = JsonUtils.parseObject(json);
            JsonArray arr = obj.getArray("stocks");
            Set<String> result = new LinkedHashSet<>();
            for (int i = 0; i < arr.size(); i++) result.add(arr.getString(i));
            return result.isEmpty() ? defaultWatchlist(market) : result;
        } catch (Exception e) {
            LOG.warn("Failed to load watchlist for {}, using defaults", market);
            return defaultWatchlist(market);
        }
        }
    }

    public void save(Market market, Set<String> stocks) {
        synchronized (lock) {
            try {
                var list = new ArrayList<String>(stocks);
                var obj = new LinkedHashMap<String, Object>();
                obj.put("market", market.name());
                obj.put("stocks", list);
                // 临时文件 + rename 原子替换，崩溃不丢原文件
                Path file = dir.resolve(market.name().toLowerCase() + ".json");
                Path tmp = dir.resolve(market.name().toLowerCase() + ".json.tmp");
                Files.writeString(tmp, JsonUtils.stringify(obj));
                try {
                    Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException e) {
                LOG.warn("Failed to save watchlist for {}", market, e);
            }
        }
    }

    private static Set<String> defaultWatchlist(Market market) {
        return switch (market) {
            case US -> Set.of("AAPL","TSLA","MSFT","GOOGL","NVDA","META","AMZN","BABA","NIO","JD");
            case HK -> Set.of("00700","09988","00388","00941","01810","02318","09618","02015","09888","09626");
            default -> Set.of("600519","000858","688017","601318","600036","000333","002475","300750","603259","600809");
        };
    }
}
