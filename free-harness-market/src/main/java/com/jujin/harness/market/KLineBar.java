package com.jujin.harness.market;
import com.jujin.harness.market.store.KLineStore;

import java.math.BigDecimal;
import java.time.LocalDate;

/** Common interface for a single OHLCV K-line bar across all data sources. */
public interface KLineBar {
    LocalDate date();
    BigDecimal open();
    BigDecimal high();
    BigDecimal low();
    BigDecimal close();
    long volume();

    /** Amount/turnover in native currency; returns BigDecimal.ZERO if unavailable. */
    default BigDecimal amount() { return BigDecimal.ZERO; }

    /**
     * 复权口径（NONE/QFQ/HFQ，见 {@code KLineStore}）；数据源未标注时返回 null。
     * 消费方（指标/回测/派生）应先确认口径再计算，避免混口径拼接。
     */
    default String adjust() { return null; }

    /**
     * OHLCV line used by adapter formatters.
     */
    default String toOhlcvString() {
        return date() + " O:" + open() + " H:" + high()
                + " L:" + low() + " C:" + close()
                + " V:" + volume();
    }
}
