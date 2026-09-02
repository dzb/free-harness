package com.jujin.agent.strategy;

import com.jujin.agent.backtest.StrategyPlugin;
import com.jujin.agent.strategy.aigu.AiguPlugin;
import com.jujin.agent.strategy.garp.GarpPlugin;
import com.jujin.agent.strategy.momentum.MomentumPlugin;
import com.jujin.agent.strategy.value.ValuePlugin;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/** Contributions for the strategies shipped with the application. */
public final class BuiltinStrategyModule implements ModuleEx {

    @Override
    public void bind(Binder b) {
        b.contribute(StrategyPlugin.class).add(MomentumPlugin.class);
        b.contribute(StrategyPlugin.class).add(ValuePlugin.class);
        b.contribute(StrategyPlugin.class).add(GarpPlugin.class);
        b.contribute(StrategyPlugin.class).add(AiguPlugin.class);
    }
}
