package com.jujin.harness.market.store;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.tool.PermissionEngine;
import com.jujin.harness.agent.tool.PermissionGlob;
import com.jujin.harness.kernel.DataLayout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiPredicate;
import java.util.regex.Pattern;

/**
 * 用户工具权限规则源 — permissions.json（用户级 dataRoot）→ {@link PermissionEngine}。
 *
 * <p>对标 cindy「能力路由表」：与宿主能力冲突/越权的工具调用不靠 prompt 劝阻，
 * 由代码从模型可见的权限判定直接拦截。规则文件是用户唯一的规则来源——
 * 文件不存在 = 无用户规则（default 决策生效）。
 *
 * <p>格式：
 * <pre>{@code
 * {
 *   "rules": [
 *     {"name": "禁删账号", "tool": "delete_account", "behavior": "DENY",
 *      "priority": 50, "reason": "账号删除需走 Web 界面二次确认"},
 *     {"name": "禁止抓取恶意域名", "tool": "web_fetch", "behavior": "DENY",
 *      "priority": 80, "field": "url", "pattern": "https://*.evil.example/*",
 *      "reason": "域名黑名单"}
 *   ]
 * }
 * }</pre>
 *
 * <p>behavior: ALLOW | DENY | ASK。priority &lt; 100（≥100 是框架内置段保留位）。
 * 带 {@code field}/{@code pattern} 的规则按**顶层参数字段**做 glob 匹配（{@code *}/{@code ?}，
 * 区分大小写），只允许 DENY/ASK——参数级 ALLOW 会被拒绝，避免通过配置放宽权限。
 * 不带字段的规则仍是工具级规则，行为与旧版一致。
 *
 * <p>热重载：WatchService 守护线程监听 dataRoot 目录变化，文件变更即
 * {@link PermissionEngine#replaceRules}（同一引擎实例换规则，注入方引用不变）。
 * 解析失败的文件不生效（保持旧规则），并告警。
 */
public final class PermissionRuleStore {

    private static final Logger LOG = LoggerFactory.getLogger(PermissionRuleStore.class);

    private final PermissionEngine engine;
    private final Path ruleFile;
    private final Thread watcher;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /** 自建引擎（打破循环依赖：DataModule 经 store.engine() 绑定 PermissionEngine）。 */
    public PermissionRuleStore() {
        this(DataLayout.dataRoot().resolve("permissions.json"));
    }

    /** 测试用：显式规则文件路径。 */
    public PermissionRuleStore(Path ruleFile) {
        this.engine = new PermissionEngine(
            java.util.List.of(), PermissionEngine.Decision.ALLOW);
        this.ruleFile = ruleFile;
        this.watcher = startWatcher();
        reload();
    }

    /** 当前引擎（注入方持有的同一实例——规则热重载在实例内换）。 */
    public PermissionEngine engine() {
        return engine;
    }

    /** 读规则文件并热重载；返回加载的规则数（文件缺失 = 0）。 */
    public synchronized int reload() {
        try {
            if (!Files.isRegularFile(ruleFile)) {
                engine.replaceRules(List.of());
                return 0;
            }
            JsonObject root = JsonUtils.parseObject(Files.readString(ruleFile));
            if (root == null) {
                LOG.warn("permissions.json 解析为空 — 保持旧规则");
                return -1;
            }
            JsonArray arr = root.getArray("rules");
            List<PermissionEngine.Rule> rules = new ArrayList<>();
            if (arr != null) {
                for (int i = 0; i < arr.size(); i++) {
                    JsonObject r = arr.getObject(i);
                    String name = r.getString("name");
                    String tool = r.getString("tool");
                    String behavior = r.getString("behavior");
                    if (name == null || tool == null || behavior == null) {
                        LOG.warn("permissions.json 规则[{}]缺 name/tool/behavior — 跳过", i);
                        continue;
                    }
                    PermissionEngine.Decision d;
                    try { d = PermissionEngine.Decision.valueOf(behavior.strip().toUpperCase()); }
                    catch (IllegalArgumentException e) {
                        LOG.warn("permissions.json 规则[{}]非法 behavior {} — 跳过", i, behavior);
                        continue;
                    }
                    int priority = r.getInt("priority") != null ? r.getInt("priority") : 50;
                    if (priority >= 100) {
                        LOG.warn("permissions.json 规则[{}] priority≥100 侵入内置段 — 跳过", i);
                        continue;
                    }

                    String field = r.getString("field");
                    String pattern = r.getString("pattern");
                    if ((field == null) != (pattern == null)) {
                        LOG.warn("permissions.json 规则[{}] field/pattern 必须同时给出 — 跳过", i);
                        continue;
                    }
                    BiPredicate<Map<String, Object>, StringBuilder> matcher = null;
                    if (field != null) {
                        // 只收紧：参数级 ALLOW 会放大权限，直接拒绝；用户要放行请删规则/用工具级
                        if (d == PermissionEngine.Decision.ALLOW) {
                            LOG.warn("permissions.json 规则[{}] 参数级 ALLOW 不允许（只收紧）— 跳过", i);
                            continue;
                        }
                        if (!field.matches("[A-Za-z0-9_-]{1,64}")) {
                            LOG.warn("permissions.json 规则[{}] field 非法（仅支持顶层键 {}）— 跳过",
                                i, field);
                            continue;
                        }
                        if (pattern.isBlank() || pattern.length() > 512) {
                            LOG.warn("permissions.json 规则[{}] pattern 为空或超过 512 字符 — 跳过", i);
                            continue;
                        }
                        final Pattern compiled;
                        try {
                            compiled = PermissionGlob.compile(pattern);
                        } catch (Exception e) {
                            LOG.warn("permissions.json 规则[{}] pattern 编译失败 — 跳过: {}",
                                i, e.getMessage());
                            continue;
                        }
                        final String fieldName = field;
                        matcher = (args, category) -> {
                            Object value = args != null ? args.get(fieldName) : null;
                            if (value == null) return false;
                            String text = String.valueOf(value);
                            if (!compiled.matcher(text).matches()) return false;
                            if (category != null) category.append(fieldName).append('=').append(text);
                            return true;
                        };
                    }
                    rules.add(PermissionEngine.Rule.of(name, tool, d, priority, matcher,
                        r.getString("reason") != null ? r.getString("reason") : name));
                }
            }
            engine.replaceRules(rules);
            LOG.info("permissions.json 热加载: {} 条用户规则", rules.size());
            return rules.size();
        } catch (Exception e) {
            LOG.warn("permissions.json 加载失败（保持旧规则）: {}", e.getMessage());
            return -1;
        }
    }

    /** 守护线程：监听 dataRoot 的文件变更事件触发重载。 */
    private Thread startWatcher() {
        Thread t = Thread.ofVirtual().name("permission-rules-watcher").start(() -> {
            try (WatchService ws = ruleFile.getFileSystem().newWatchService()) {
                Path dir = ruleFile.getParent();
                if (dir == null || !Files.isDirectory(dir)) return;
                dir.register(ws, StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY, StandardWatchEventKinds.ENTRY_DELETE);
                while (!closed.get()) {
                    WatchKey key = ws.take();   // 阻塞——虚拟线程廉价
                    try {
                        for (var event : key.pollEvents()) {
                            if (ruleFile.getFileName().equals(event.context())) reload();
                        }
                    } finally {
                        key.reset();
                    }
                }
            } catch (InterruptedException e) {
                // 关闭信号
            } catch (Exception e) {
                LOG.warn("permissions.json 监听退出（热重载停用，重启生效）: {}", e.getMessage());
            }
        });
        return t;
    }

    /** 停止监听线程（RuntimeHook stop）。 */
    public void close() {
        closed.set(true);
        if (watcher != null) watcher.interrupt();
    }
}
