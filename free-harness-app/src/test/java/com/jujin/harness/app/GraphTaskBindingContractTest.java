package com.jujin.harness.app;

import com.jujin.harness.app.diagnosis.DiagnosisModule;

import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 图 task 绑定键 ⇔ TaskHandler 注册键 静态契约
 * （2026-11-17 事故：改名 {@code risk:round_N} → {@code risk_round_N} 时只改了
 * 注册侧，图里仍写 {@code @risk:round_0}——单元测试全绿，直到 full DAG 跑到
 * risk 节点才以 "No task handler is bound with id 'risk:round_0'" 失败，
 * 白烧 15 分钟 LLM 调用）。
 *
 * <p>本测试从两侧取证后比对：图 JSON 的 {@code task} 字段（去掉 {@code @}）
 * 必须能在 {@code DiagnosisModule} 的 {@code task(b, "...")} 注册里找到。
 * 无需容器、毫秒级，覆盖所有节点（含 debate/risk 轮次展开）。
 */
class GraphTaskBindingContractTest {

    /** 模块根健壮解析：surefire 的 user.dir 可能是模块根或 reactor 根——
     *  找不到必须失败（此前静默 return 使本测试形同虚设）。 */
    private static Path moduleFile(String rel) {
        var candidates = new java.util.ArrayList<Path>();
        candidates.add(Path.of(rel));
        candidates.add(Path.of("free-harness-app", rel));
        // user.dir 可能被其他测试改到 target/test-work——从 classpath 的 target/classes
        // 回溯模块根，再不行从当前目录向上找含 pom.xml 的 free-harness-app
        for (String cp : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
            if (cp.endsWith("target/classes") || cp.endsWith("target/classes/")) {
                Path base = Path.of(cp).getParent().getParent();
                candidates.add(base.resolve(rel));
                candidates.add(base.getParent().resolve("free-harness-app").resolve(rel));
            }
        }
        Path cursor = Path.of("").toAbsolutePath();
        for (int i = 0; i < 4 && cursor != null; i++, cursor = cursor.getParent()) {
            candidates.add(cursor.resolve(rel));
            candidates.add(cursor.resolve("free-harness-app").resolve(rel));
        }
        for (Path c : candidates) {
            if (Files.exists(c)) return c;
        }
        fail("找不到源码文件 " + rel + "（user.dir=" + System.getProperty("user.dir")
            + "，候选 " + candidates.size() + " 个）— 契约测试不能静默跳过");
        return null;
    }

    /** 从图 JSON 抽取全部 task 绑定键（去 @）。 */
    private static LinkedHashSet<String> graphTaskKeys() throws Exception {
        String json = Files.readString(moduleFile("src/main/resources/graphs/stock-diagnosis.json"));
        JsonObject root = JsonUtils.parseObject(json);
        assertNotNull(root, "图 JSON 解析失败");
        JsonArray nodes = root.getArray("nodes");
        assertNotNull(nodes, "图缺 nodes");
        var keys = new LinkedHashSet<String>();
        for (int i = 0; i < nodes.size(); i++) {
            JsonObject n = nodes.getObject(i);
            String task = n.getString("task");
            if (task == null || task.isBlank()) continue;
            keys.add(task.startsWith("@") ? task.substring(1) : task);
        }
        return keys;
    }

    /** 从 DiagnosisModule 源码抽取注册键（含 "前缀" + 变量 形式展开）。 */
    private static LinkedHashSet<String> registeredKeys() throws Exception {
        String src = Files.readString(moduleFile("src/main/java/com/jujin/harness/app/diagnosis/DiagnosisModule.java"));
        var keys = new LinkedHashSet<String>();
        // 直接字面量：task(b, "core:collect", ...)
        Matcher direct = Pattern.compile("task\\(b,\\s*\"([^\"]+)\"\\s*,").matcher(src);
        while (direct.find()) keys.add(direct.group(1));
        // 拼接形式：task(b, "debate_bull_" + round, ...) / task(b, "risk_round_" + round, ...)
        // 轮次上界按来源区分：debate = PipelineContract.DEBATE_ROUNDS_MAX(4)，risk = RISK_ROUNDS(2)
        Matcher concat = Pattern.compile("task\\(b,\\s*\"([a-z_]+_)\"\\s*\\+\\s*round").matcher(src);
        while (concat.find()) {
            String prefix = concat.group(1);
            int max = prefix.startsWith("debate_") ? 4 : 2;
            for (int r = 0; r < max; r++) keys.add(prefix + r);
        }
        return keys;
    }

    @Test
    void everyGraphTaskHasRegisteredHandler() throws Exception {
        var graphKeys = graphTaskKeys();
        var registered = registeredKeys();
        assertFalse(graphKeys.isEmpty(), "图中未抽到任何 task 绑定（格式变更？）");
        assertFalse(registered.isEmpty(), "DiagnosisModule 未抽到任何注册键（写法变更？）");

        var missing = graphKeys.stream().filter(k -> !registered.contains(k)).toList();
        assertTrue(missing.isEmpty(),
            "图里引用了未注册的 TaskHandler（运行时会在该节点炸、且已烧掉前置 LLM 调用）：\n  "
                + String.join("\n  ", missing)
                + "\n已注册: " + registered);
    }

    @Test
    void everyRegisteredHandlerIsUsedByGraph() throws Exception {
        var graphKeys = graphTaskKeys();
        var registered = registeredKeys();
        // 反向：注册了但图里没引用 = 死绑定（改名后遗留的旧键会在这里暴露）
        var unused = registered.stream().filter(k -> !graphKeys.contains(k)).toList();
        assertTrue(unused.isEmpty(),
            "注册了图里不存在的 TaskHandler（改名遗留?）：" + unused
                + "\n图中实际引用: " + graphKeys);
    }
}
