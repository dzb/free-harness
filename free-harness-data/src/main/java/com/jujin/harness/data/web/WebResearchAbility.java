package com.jujin.harness.data.web;

import com.jujin.harness.data.ability.Ability;
import com.jujin.harness.data.tools.ToolDef;
import java.util.List;

/**
 * Web 研究能力 — 把 {@link WebToolsService} 的 ghost 工具对（web_search/web_fetch）
 * 以 Ability 名义注册进能力池。本类只是能力元数据 + 工具面的载体；搜索链、跑题守卫、
 * SSRF 防御都在 WebToolsService 内。
 */
public final class WebResearchAbility implements Ability {

    private final WebToolsService web;

    @com.jujin.freeway.ioc.annotation.Inject
    public WebResearchAbility(WebToolsService web) { this.web = web; }

    @Override public String id() { return "web-research"; }

    @Override public String title() { return "Web 研究"; }

    @Override public String whenToUse() {
        return "核验财经信息的可核验性：政策原文（site:csrc.gov.cn）、公司公告、行业数据、"
            + "时效过滤（after:日期）；以及对单个 URL 抓取正文阅读原文。"
            + "分析师报告引用了无来源的数字、或需要官方口径时用它验证。";
    }

    @Override
    public List<ToolDef> tools(Bindings run) {
        if (web == null || !web.enabled()) return List.of();
        return web.tools().stream()
            .map(t -> ToolDef.builder(t.name())
                .description(t.description())
                .readOnly()
                .executor(args -> web.execute(t.name(), args))
                .build())
            .toList();
    }
}
