package com.jujin.harness.market;

import com.jujin.freeway.ioc.Container;
import com.jujin.freeway.ioc.RuntimeHook;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import com.jujin.harness.kernel.CollectSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;

/**
 * 启动时把 {@code collect.kline.earliest} 灌进 {@link CollectSettings}（静态口径，
 * 采集链路在静态上下文里读它；与 {@link RateLimitApplier} 同一套路）。
 *
 * <p>配置非法（格式错）→ 保留默认地板并告警，不因一个可选项挡住启动。
 */
public final class CollectSettingsApplier implements RuntimeHook {

    private static final Logger LOG = LoggerFactory.getLogger(CollectSettingsApplier.class);

    private final String earliest;
    private final String tencentDisabled;

    @Inject
    public CollectSettingsApplier(
            @Symbol("${collect.kline.earliest:2015-01-01}") String earliest,
            @Symbol("${collect.tencent.disabled:false}") String tencentDisabled) {
        this.earliest = earliest;
        this.tencentDisabled = tencentDisabled;
    }

    @Override
    public void start(Container container) {
        LocalDate parsed = null;
        try {
            parsed = LocalDate.parse(earliest.trim());
        } catch (DateTimeParseException | NullPointerException e) {
            LOG.warn("非法 {}={} → 沿用默认地板 {}",
                CollectSettings.KLINE_EARLIEST_KEY, earliest, CollectSettings.DEFAULT_KLINE_EARLIEST);
        }
        CollectSettings.setKlineEarliest(parsed);
        boolean disabled = "true".equalsIgnoreCase(
            tencentDisabled != null ? tencentDisabled.strip() : "false");
        CollectSettings.setTencentDisabled(disabled);
        LOG.info("日线历史地板 applied: {}；腾讯源{}", CollectSettings.klineEarliest(),
            disabled ? "已禁用（collect.tencent.disabled=true）" : "启用");
    }
}
