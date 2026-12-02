package com.jujin.harness.kernel.config;

import com.jujin.freeway.commons.toml.TomlUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** JSON/TOML 配置读写：格式选择、扁平化、pretty 输出与往返。 */
class ConfigFileTest {

    @Test
    void resolvesTomlFirstThenJson(@TempDir Path dir) throws Exception {
        var json = ConfigFile.resolve(dir);
        assertEquals(ConfigFile.Format.JSON, json.format());
        assertFalse(json.exists());

        Files.writeString(dir.resolve("config.json"), "{\"A\":1}");
        var activeJson = ConfigFile.resolve(dir);
        assertEquals(ConfigFile.Format.JSON, activeJson.format());
        assertEquals("1", ConfigFile.readFlat(activeJson).get("A"));

        Files.writeString(dir.resolve("config.toml"), "A = 2\n");
        var activeToml = ConfigFile.resolve(dir);
        assertEquals(ConfigFile.Format.TOML, activeToml.format());
        assertEquals("2", ConfigFile.readFlat(activeToml).get("A"), "TOML 优先");
        assertTrue(ConfigFile.bothPresent(dir));
    }

    @Test
    void flattensNestedAndListsWithAliases() {
        Map<String, Object> tree = new LinkedHashMap<>();
        tree.put("LLM_API_KEY", "sk-x");
        tree.put("WEB_TOOLS_ENABLED", true);
        tree.put("BACKENDS", List.of("deepseek", "ddg"));
        tree.put("diagnosis", Map.of("debateCompress", true, "rounds", 3));

        var flat = ConfigFile.flatten(tree);
        assertEquals("sk-x", flat.get("LLM_API_KEY"), "顶层键原样");
        assertEquals("true", flat.get("WEB_TOOLS_ENABLED"));
        assertEquals("deepseek,ddg", flat.get("BACKENDS"), "标量数组逗号串");
        assertEquals("true", flat.get("diagnosis.debateCompress"));
        assertEquals("true", flat.get("DIAGNOSIS_DEBATE_COMPRESS"), "嵌套键补 UPPER_SNAKE 别名");
    }

    @Test
    void readsTomlTables() throws Exception {
        Path f = Files.createTempFile("cfg", ".toml");
        Files.writeString(f, """
            LLM_API_KEY = "sk-toml"
            WEB_TOOLS_ENABLED = true
            WEB_SEARCH_BACKENDS = ["deepseek", "ddg"]

            [diagnosis]
            debateRounds = 2
            """);
        var flat = ConfigFile.readFlat(new ConfigFile.Active(f, ConfigFile.Format.TOML));
        assertEquals("sk-toml", flat.get("LLM_API_KEY"));
        assertEquals("true", flat.get("WEB_TOOLS_ENABLED"));
        assertEquals("deepseek,ddg", flat.get("WEB_SEARCH_BACKENDS"));
        assertEquals("2", flat.get("diagnosis.debateRounds"));
        assertEquals("2", flat.get("DIAGNOSIS_DEBATE_ROUNDS"));
    }

    @Test
    void writesPrettyJsonAndRoundTrips(@TempDir Path dir) throws Exception {
        var active = new ConfigFile.Active(dir.resolve("config.json"), ConfigFile.Format.JSON);
        var tree = new LinkedHashMap<String, Object>();
        tree.put("LLM_API_KEY", "sk-json");
        tree.put("WEB_TOOLS_ENABLED", true);
        ConfigFile.write(active, tree);

        String text = Files.readString(active.path());
        assertTrue(text.contains("\n"), "JSON 必须 pretty 输出");
        assertTrue(text.contains("  \"LLM_API_KEY\""), text);
        var flat = ConfigFile.readFlat(active);
        assertEquals("sk-json", flat.get("LLM_API_KEY"));
        assertEquals("true", flat.get("WEB_TOOLS_ENABLED"));
    }

    @Test
    void writesTomlThatFreewayCanParse(@TempDir Path dir) throws Exception {
        var active = new ConfigFile.Active(dir.resolve("config.toml"), ConfigFile.Format.TOML);
        var tree = new LinkedHashMap<String, Object>();
        tree.put("LLM_API_KEY", "sk-\"quoted\"");
        tree.put("LLM_MAX_CONCURRENCY", 4);
        tree.put("WEB_TOOLS_ENABLED", true);
        tree.put("WEB_SEARCH_BACKENDS", List.of("deepseek", "ddg"));
        tree.put("diagnosis", Map.of("debateRounds", 2));
        ConfigFile.write(active, tree);

        String text = Files.readString(active.path());
        assertFalse(TomlUtils.parse(text).isEmpty(), "写出的 TOML 必须能被 Freeway 解析");
        var flat = ConfigFile.readFlat(active);
        assertEquals("sk-\"quoted\"", flat.get("LLM_API_KEY"), "引号转义往返");
        assertEquals("4", flat.get("LLM_MAX_CONCURRENCY"));
        assertEquals("deepseek,ddg", flat.get("WEB_SEARCH_BACKENDS"));
        assertEquals("2", flat.get("diagnosis.debateRounds"));
    }

    @Test
    void writesFloatsAsStringsBecauseTomlSubsetRejectsThem(@TempDir Path dir) throws Exception {
        var active = new ConfigFile.Active(dir.resolve("config.toml"), ConfigFile.Format.TOML);
        var tree = new LinkedHashMap<String, Object>();
        tree.put("LLM_FAST_TEMPERATURE", 0.4);
        ConfigFile.write(active, tree);

        var flat = ConfigFile.readFlat(active);
        assertEquals("0.4", flat.get("LLM_FAST_TEMPERATURE"));
    }
}
