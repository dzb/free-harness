package com.jujin.harness.app.boot;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.kernel.AtomicWrite;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 首启状态（docs/first-run.md §9）——持久化到 {@code runtime/boot.json}。
 *
 * <p>stage：{@code pending}（未开始）/ {@code collecting}（快速采集中）/
 * {@code ready}（达就绪条件）/ {@code failed}（采集完成但未就绪或异常）。
 * 读取必须容忍缺失/损坏文件（视为 pending），绝不因状态文件坏掉阻塞启动。
 */
public final class BootState {

    private static final Logger LOG = LoggerFactory.getLogger(BootState.class);

    public int version = 1;
    public String stage = "pending";
    public String mode = "fast";
    public String sinceDate;
    public String startedAt;
    public String completedAt;
    public List<String> watchlist = new ArrayList<>();
    public List<String> skipped = new ArrayList<>();
    public String error;
    /**
     * 上次落盘时解析出的 DATA_DIR（旧字段名 appDataDir，读取时兼容旧 boot.json）。
     * 本次启动若与它不一致，说明数据落点变了（换安装目录 / 改 HARNESS_DATA_DIR）——视为首启重新自举。
     */
    public String dataDir;
    /** 后台全量补数：pending / scheduled / running / done / failed。 */
    public String backgroundStage = "pending";
    public String backgroundSinceDate;
    public String backgroundCompletedAt;
    public String backgroundError;

    public Map<String, Object> toJson() {
        var m = new LinkedHashMap<String, Object>();
        m.put("version", version);
        m.put("stage", stage);
        m.put("mode", mode);
        if (sinceDate != null) m.put("sinceDate", sinceDate);
        if (startedAt != null) m.put("startedAt", startedAt);
        if (completedAt != null) m.put("completedAt", completedAt);
        m.put("watchlist", List.copyOf(watchlist));
        m.put("skipped", List.copyOf(skipped));
        if (error != null) m.put("error", error);
        if (dataDir != null) m.put("dataDir", dataDir);
        m.put("backgroundStage", backgroundStage);
        if (backgroundSinceDate != null) m.put("backgroundSinceDate", backgroundSinceDate);
        if (backgroundCompletedAt != null) m.put("backgroundCompletedAt", backgroundCompletedAt);
        if (backgroundError != null) m.put("backgroundError", backgroundError);
        return m;
    }

    static BootState fromJson(JsonObject o) {
        var s = new BootState();
        if (o == null) return s;
        Integer v = o.getInt("version");
        if (v != null) s.version = v;
        s.stage = o.getString("stage") != null ? o.getString("stage") : "pending";
        s.mode = o.getString("mode") != null ? o.getString("mode") : "fast";
        s.sinceDate = o.getString("sinceDate");
        s.startedAt = o.getString("startedAt");
        s.completedAt = o.getString("completedAt");
        s.error = o.getString("error");
        // 兼容旧 boot.json 的字段名 appDataDir
        s.dataDir = o.getString("dataDir") != null ? o.getString("dataDir") : o.getString("appDataDir");
        readList(o.getArray("watchlist"), s.watchlist);
        readList(o.getArray("skipped"), s.skipped);
        String bgStage = o.getString("backgroundStage");
        if (bgStage != null) s.backgroundStage = bgStage;
        s.backgroundSinceDate = o.getString("backgroundSinceDate");
        s.backgroundCompletedAt = o.getString("backgroundCompletedAt");
        s.backgroundError = o.getString("backgroundError");
        return s;
    }

    private static void readList(JsonArray arr, List<String> target) {
        if (arr == null || arr.isEmpty()) return;
        for (int i = 0; i < arr.size(); i++) {
            String v = arr.getString(i);
            if (v != null && !v.isBlank()) target.add(v);
        }
    }

    /** 缺失/损坏 → 新建 pending 状态（只告警，不抛）。 */
    public static BootState load(Path file) {
        if (file == null || !Files.exists(file)) return new BootState();
        try {
            return fromJson(JsonUtils.parseObject(Files.readString(file)));
        } catch (Exception e) {
            LOG.warn("[boot] state file unreadable ({}): {}", file, e.getMessage());
            return new BootState();
        }
    }

    /** 落盘前盖章本次启动解析出的 DATA_DIR（下次启动据此判断数据是否搬过家）。 */
    public void save(Path file) throws Exception {
        if (file == null) return;
        try {
            dataDir = com.jujin.harness.kernel.DataLayout.dataDir().toString();
        } catch (RuntimeException e) {
            // 解析失败由启动路径自己报（不可写会直接失败），这里不拦
        }
        var parent = file.getParent();
        if (parent != null) Files.createDirectories(parent);
        AtomicWrite.write(file, JsonUtils.toJson(toJson()));
    }
}
