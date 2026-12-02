package com.jujin.harness.app.boot;

import com.jujin.harness.diagnosis.LlmRuntimeConfig;
import com.jujin.harness.kernel.config.ConfigFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

/** /setup 的 LLM 密钥入口：校验、热生效、合并落盘与权限。 */
class LlmSetupServiceTest {

    @Test
    void saveHotAppliesAndPersistsWithoutLosingOtherKeys(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.json");
        Files.writeString(cfg, "{\"OTHER_KEY\":\"keep\",\"LLM_FAST_MODEL\":\"m1\"}");
        var creds = new LlmRuntimeConfig("", null, null, false);
        var service = new LlmSetupService(creds, null, cfg);

        var result = service.save("sk-1234567890", "https://gw.example/v1");

        assertTrue(creds.configured(), "热生效：凭据立即更新");
        assertEquals("sk-1234567890", creds.apiKey());
        assertEquals("https://gw.example/v1", creds.baseUrl());
        assertEquals(true, result.get("applied"));

        String body = Files.readString(cfg);
        assertTrue(body.contains("\n"), "config.json 必须格式化输出（便于手工编辑）");
        assertTrue(body.contains("  \"LLM_API_KEY\""), "顶层键应缩进\n" + body);
        assertTrue(body.contains("LLM_API_KEY"));
        assertTrue(body.contains("sk-1234567890"));
        assertTrue(body.contains("https://gw.example/v1"));
        assertTrue(body.contains("OTHER_KEY"), "合并写回，不丢其它配置");
        assertTrue(body.contains("LLM_FAST_MODEL"));
        // 600 权限只在 POSIX 文件系统可断言；Windows 无 POSIX 属性视图
        if (Files.getFileAttributeView(cfg, PosixFileAttributeView.class) != null) {
            assertEquals(PosixFilePermissions.fromString("rw-------"),
                Files.getPosixFilePermissions(cfg), "配置文件权限必须 600");
        }
    }

    @Test
    void rejectsBlankKey(@TempDir Path dir) {
        var service = new LlmSetupService(new LlmRuntimeConfig("", null, null, false), null, dir.resolve("c.json"));
        assertThrows(IllegalArgumentException.class, () -> service.save("  ", null));
        assertThrows(IllegalArgumentException.class, () -> service.save(null, null));
    }

    @Test
    void rejectsShortKey(@TempDir Path dir) {
        var service = new LlmSetupService(new LlmRuntimeConfig("", null, null, false), null, dir.resolve("c.json"));
        assertThrows(IllegalArgumentException.class, () -> service.save("short", null));
    }

    @Test
    void rejectsNonHttpBaseUrl(@TempDir Path dir) {
        var service = new LlmSetupService(new LlmRuntimeConfig("", null, null, false), null, dir.resolve("c.json"));
        assertThrows(IllegalArgumentException.class,
            () -> service.save("sk-1234567890", "ftp://example"));
    }

    @Test
    void statusMasksKey(@TempDir Path dir) {
        var creds = new LlmRuntimeConfig("sk-1234567890", "https://gw.example/v1", null, false);
        var service = new LlmSetupService(creds, null, dir.resolve("c.json"));

        var status = service.status();
        assertEquals(true, status.get("configured"));
        assertEquals("…7890", status.get("masked"));
        assertFalse(status.toString().contains("1234567890"), "完整 key 永不回显");
    }

    @Test
    void corruptConfigIsBackedUpAndRewritten(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.json");
        Files.writeString(cfg, "{broken");
        var creds = new LlmRuntimeConfig("", null, null, false);
        var service = new LlmSetupService(creds, null, cfg);

        service.save("sk-1234567890", null);

        assertTrue(Files.exists(dir.resolve("config.json.bak")), "损坏配置先备份");
        assertTrue(Files.readString(cfg).contains("LLM_API_KEY"));
        assertTrue(creds.configured());
    }

    @Test
    void savesProviderAndModelsIntoActiveToml(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.toml");
        Files.writeString(cfg, "OTHER_KEY = \"keep\"\n");
        var creds = new LlmRuntimeConfig("", null, null, false);
        var service = new LlmSetupService(creds, null, cfg);

        service.save("sk-1234567890", "https://api.openai.com/v1", "openai",
            "gpt-4.1-mini", "gpt-4.1", null, "off");

        assertEquals("openai", creds.providerId());
        assertEquals("gpt-4.1-mini", creds.fastModel());
        assertEquals("gpt-4.1", creds.deepModel());
        assertFalse(creds.thinkingEnabled(), "thinkingMode=off 热生效");
        String body = Files.readString(cfg);
        assertTrue(body.contains("LLM_PROVIDER = \"openai\""), body);
        assertTrue(body.contains("LLM_FAST_MODEL = \"gpt-4.1-mini\""), body);
        assertTrue(body.contains("OTHER_KEY"), "TOML 写回保留其它键");
        assertEquals(ConfigFile.Format.TOML, ConfigFile.resolve(dir).format());
    }

    @Test
    void keyOnlySaveDoesNotOverwriteExistingModels(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("config.json");
        Files.writeString(cfg, "{\"LLM_FAST_MODEL\":\"custom-fast\",\"OTHER\":\"keep\"}");
        var creds = new LlmRuntimeConfig("", null, null, false);
        var service = new LlmSetupService(creds, null, cfg);

        service.save("sk-1234567890", null);

        String body = Files.readString(cfg);
        assertTrue(body.contains("custom-fast"), "只改 key 不应覆盖文件里的模型: " + body);
        assertTrue(creds.configured());
    }

    @Test
    void ollamaAllowsBlankKey(@TempDir Path dir) throws Exception {
        var creds = new LlmRuntimeConfig("", null, null, false);
        var service = new LlmSetupService(creds, null, dir.resolve("config.json"));

        service.save(null, null, "ollama", "qwen3:8b", "qwen3:8b", null, null);

        assertTrue(creds.configured(), "本地 provider 用占位 key");
        assertTrue(creds.baseUrl().contains("11434"), creds.baseUrl());
        assertEquals("ollama", creds.providerId());
    }

    @Test
    void rejectsUnknownProvider(@TempDir Path dir) {
        var service = new LlmSetupService(new LlmRuntimeConfig("", null, null, false),
            null, dir.resolve("config.json"));
        assertThrows(IllegalArgumentException.class,
            () -> service.save("sk-1234567890", null, "nope", null, null, null, null));
    }
}
