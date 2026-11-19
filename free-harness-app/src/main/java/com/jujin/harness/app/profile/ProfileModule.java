package com.jujin.harness.app.profile;

import com.jujin.freeway.http.route.Route;
import com.jujin.freeway.ioc.Binder;
import com.jujin.freeway.ioc.ModuleEx;

/**
 * 用户画像域装配（审计 2026-11-19 S1：从 AppModule 拆出）。
 * 职责：画像存储/匹配器/选股器装配 + {@code /api/profile*} 路由面。
 */
public final class ProfileModule implements ModuleEx {

    @Override
    public void bind(Binder binder) {
        binder.bind(UserProfileStore.class).to(UserProfileStore.class);
        binder.bind(ProfileGuidanceAgent.class).to(ProfileGuidanceAgent.class);
        binder.bind(StyleMatcher.class).to(StyleMatcher.class);
        binder.bind(StyleBasedStockPicker.class).to(StyleBasedStockPicker.class);

        var routes = binder.contribute(Route.class);
        routes.add(Route.get("/api/profile", ProfileHandlers.GetProfile.class));
        routes.add(Route.put("/api/profile", ProfileHandlers.PutProfile.class));

        // ── Profile guidance endpoints ───────────────────────────
        routes.add(Route.post("/api/profile/guidance/start", ProfileHandlers.StartGuidance.class));
        routes.add(Route.post("/api/profile/guidance/answer", ProfileHandlers.AnswerGuidance.class));
        routes.add(Route.post("/api/profile/guidance/confirm", ProfileHandlers.ConfirmProfile.class));
    }
}
