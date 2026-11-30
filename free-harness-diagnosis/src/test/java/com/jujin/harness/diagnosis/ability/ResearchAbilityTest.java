package com.jujin.harness.diagnosis.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.agent.tool.ToolDef;
import com.jujin.harness.diagnosis.store.ThesisStore;
import com.jujin.harness.market.store.CorporateEventStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 研究闭环工具：thesis 保存/读取/列表/结案 + 催化剂日历。 */
class ResearchAbilityTest {

    private static ToolDef tool(ResearchAbility a, String name) {
        return a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void saveThenGetAndList(@TempDir Path dir) throws Exception {
        var a = ResearchAbility.withSources(new ThesisStore(dir), null);
        var saved = tool(a, "thesis_save").execute(JsonUtils.parseObject(
            "{\"code\":\"600519\",\"title\":\"高端白酒修复\",\"assumptions\":[\"需求回暖\"],"
                + "\"evidence\":[\"批价企稳\"],\"invalidation\":\"批价跌破 2000\"}"));
        assertTrue(saved.contains("高端白酒修复"));
        var got = tool(a, "thesis_get").execute(JsonUtils.parseObject("{\"code\":\"600519\"}"));
        assertTrue(got.contains("高端白酒修复"));
        var list = JsonUtils.parseObject(tool(a, "thesis_list")
            .execute(JsonUtils.parseObject("{}")));
        assertEquals(1, list.getInt("count").intValue());
    }

    @Test
    void calendarMergesThesisAndCorporateEvents(@TempDir Path dir) throws Exception {
        var today = LocalDate.now();
        var future = today.plusDays(5).toString();
        var ev = new CorporateEventStore.CorporateEvent(today.plusDays(3),
            new BigDecimal("2.5"), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, "hithink-dump");
        var a = ResearchAbility.withSources(new ThesisStore(dir), code -> List.of(ev));
        tool(a, "thesis_save").execute(JsonUtils.parseObject(
            "{\"code\":\"600519\",\"title\":\"事件驱动\",\"catalysts\":[{\"date\":\"" + future
                + "\",\"label\":\"业绩预告\"}]}"));
        var m = JsonUtils.parseObject(tool(a, "get_catalyst_calendar")
            .execute(JsonUtils.parseObject("{\"code\":\"600519\",\"days\":30}")));
        assertEquals(2, m.getInt("count").intValue(), "thesis + corporate 两条");
        var types = m.getArray("entries");
        boolean hasThesis = false;
        boolean hasCorp = false;
        for (int i = 0; i < types.size(); i++) {
            String t = types.getObject(i).getString("type");
            hasThesis |= "thesis".equals(t);
            hasCorp |= "corporate".equals(t);
        }
        assertTrue(hasThesis);
        assertTrue(hasCorp);
    }

    @Test
    void closeMarksStatus(@TempDir Path dir) throws Exception {
        var a = ResearchAbility.withSources(new ThesisStore(dir), null);
        tool(a, "thesis_save").execute(JsonUtils.parseObject("{\"code\":\"000001\",\"title\":\"x\"}"));
        var closed = tool(a, "thesis_close").execute(JsonUtils.parseObject(
            "{\"code\":\"000001\",\"status\":\"closed\",\"outcome\":\"目标达成\"}"));
        assertTrue(closed.contains("closed"));
        assertTrue(closed.contains("目标达成"));
    }
}
