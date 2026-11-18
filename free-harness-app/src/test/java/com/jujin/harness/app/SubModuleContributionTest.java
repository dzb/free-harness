package com.jujin.harness.app;

import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.Freeway;
import com.jujin.freeway.ioc.ModuleEx;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.SubModule;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * S4（审计 2026-11-19）：freeway 2.0.0 下 {@code @SubModule} 的 contribution 排空实验。
 *
 * <p>背景：1.5.7 实测子模块的 {@code b.contribute(...)} 不排空、registry 注入空表
 * （AGENTS.md 记录，当时未复验 2.0.0）——BacktestModule 因此手工
 * {@code new BuiltinStrategyModule().bind(b)} 绕过模块声明。本实验在 2.0.0 下
 * 实证子模块行为：
 * <ol>
 *   <li>子模块 contribute 的 extension 是否排空进容器；</li>
 *   <li>消费 {@code List<T>} 的绑定能否拿到子模块贡献的实例。</li>
 * </ol>
 * 若两条都绿 → BacktestModule 可回归 @SubModule 声明式写法；仍红 → 维持手工 bind
 * 并把本测试改为钉住"2.0.0 仍不排空"的事实（防止有人凭旧印象改回去）。
 */
class SubModuleContributionTest {

    /** 实验用扩展点。 */
    static final class Probe {
        final String name;
        Probe(String name) { this.name = name; }
    }

    /** 消费 List&lt;Probe&gt; 的绑定（1.5.7 事故形态：注入空表）。 */
    static final class Consumer {
        final List<Probe> probes;
        @Inject Consumer(List<Probe> probes) { this.probes = probes; }
    }

    /** 子模块：contribute 一个 Probe + 绑定消费者。 */
    static final class Child implements ModuleEx {
        @Override public void bind(Binder b) {
            b.contribute(Probe.class).add(new Probe("from-child"));
            b.bind(Consumer.class).to(Consumer.class);
        }
    }

    /** 父模块：仅声明 @SubModule（1.5.7 下这个声明会让贡献丢失）。 */
    @SubModule(Child.class)
    static final class Parent implements ModuleEx {
        @Override public void bind(Binder b) { }
    }

    @Test
    void subModuleContributionsDrainInTwoDotZero() {
        try (var c = Freeway.create(new Parent())) {
            var probes = c.extension(Probe.class).all();
            assertEquals(1, probes.size(),
                "2.0.0 子模块 contribute 必须排空（1.5.7 曾丢失）— 实际 " + probes.size());
            var consumer = c.get(Consumer.class);
            assertEquals(1, consumer.probes.size(),
                "List<T> 注入必须拿到子模块贡献（1.5.7 曾空表）");
            assertEquals("from-child", consumer.probes.get(0).name);
        }
    }
}
