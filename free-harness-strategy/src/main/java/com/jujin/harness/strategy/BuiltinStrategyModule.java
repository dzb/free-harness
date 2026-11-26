package com.jujin.harness.strategy;

import com.jujin.harness.backtest.plugin.StrategyPlugin;
import com.jujin.harness.strategy.aigu.AiguPlugin;
import com.jujin.harness.strategy.aigu2.Aigu2Plugin;
import com.jujin.harness.strategy.garp.GarpPlugin;
import com.jujin.harness.strategy.momentum.MomentumPlugin;
import com.jujin.harness.strategy.value.ValuePlugin;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/** Contributions for the strategies shipped with the application. */
public final class BuiltinStrategyModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.contribute(StrategyPlugin.class).addDeferred(MomentumPlugin.class);
        b.contribute(StrategyPlugin.class).addDeferred(ValuePlugin.class);
        b.contribute(StrategyPlugin.class).addDeferred(GarpPlugin.class);
        b.contribute(StrategyPlugin.class).addDeferred(AiguPlugin.class);
        b.contribute(StrategyPlugin.class).addDeferred(Aigu2Plugin.class);
    }
}
