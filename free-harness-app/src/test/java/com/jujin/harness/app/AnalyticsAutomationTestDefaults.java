package com.jujin.harness.app;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 全 app 测试默认关闭按需分析层预热：容器级测试里的 backtest 会触发真实 Python 导出
 * （先尝试创建 venv/pip install duckdb，失败前占用 MaintenanceGuard lease 数分钟），
 * 会与 ops 的维护窗口测试抢 in-flight 计数。
 *
 * <p>需要验证预热的测试（AnalyticsWarmupAutomationTest）显式 setProperty(true) 并
 * 在 finally 恢复，本扩展只负责其余测试的默认值。
 */
public final class AnalyticsAutomationTestDefaults implements BeforeAllCallback {
    @Override
    public void beforeAll(ExtensionContext context) {
        System.setProperty("analytics.automation.enabled", "false");
    }
}
