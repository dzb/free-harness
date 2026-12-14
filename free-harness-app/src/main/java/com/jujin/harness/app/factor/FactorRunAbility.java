package com.jujin.harness.app.factor;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import java.util.List;

/**
 * 因子运行/筛选工具（E2 契约骨架）：仅声明工具合同，执行器抛 UnsupportedOperationException。
 * 本切片不注册到 AgentSpec，不改变工具计数。
 */
public final class FactorRunAbility implements Ability {

    @Override public String id() { return "factor-run"; }
    @Override public String title() { return "因子运行（骨架）"; }

    @Override
    public String whenToUse() {
        return "（骨架）需要全量运行自定义因子或按自定义因子评分筛选时使用；当前未实现。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        return List.of(
            ToolDef.builder("factor_run")
                .description("（骨架）提交自定义因子全量运行，返回 runId；当前未实现。")
                .param("factorRef", "custom:<id>@vN")
                .param("start", "YYYY-MM-DD")
                .param("end", "YYYY-MM-DD")
                .param("universe", "默认 CN", false)
                .param("params", "object", false, "参数覆盖")
                .param("codes", "array", false, "限定代码（≤50）")
                .alwaysAsk()
                .heavy()
                .timeoutMs(120_000)
                .executor(args -> { throw new UnsupportedOperationException("factor_run 未实现"); })
                .build(),
            ToolDef.builder("factor_run_status")
                .description("（骨架）查询因子运行状态；当前未实现。")
                .param("runId", "运行 id")
                .readOnly()
                .timeoutMs(5_000)
                .executor(args -> { throw new UnsupportedOperationException("factor_run_status 未实现"); })
                .build(),
            ToolDef.builder("factor_run_cancel")
                .description("（骨架）取消因子运行；当前未实现。")
                .param("runId", "运行 id")
                .alwaysAsk()
                .timeoutMs(5_000)
                .executor(args -> { throw new UnsupportedOperationException("factor_run_cancel 未实现"); })
                .build(),
            ToolDef.builder("screen_factor")
                .description("（骨架）按自定义因子评分筛选股票；当前未实现。")
                .param("profileId", "自定义画像 id")
                .param("date", "YYYY-MM-DD")
                .param("limit", "integer", false, "返回数量")
                .readOnly()
                .heavy()
                .timeoutMs(120_000)
                .executor(args -> { throw new UnsupportedOperationException("screen_factor 未实现"); })
                .build()
        );
    }
}
