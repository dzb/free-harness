package com.jujin.harness.market.ability;

import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.harness.agent.ability.Ability;
import com.jujin.harness.market.service.SectorMembersService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** get_sector_members 工具（经注入取数口，不打网络）。 */
class SectorMembersToolTest {

    @Test
    void returnsMembersAndCount() throws Exception {
        var a = QuotesAbility.withSectorMembers((sector, limit) -> List.of(
            new SectorMembersService.Member("600519", "贵州茅台", 1460.0, 1.23)));
        var tool = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("get_sector_members")).findFirst().orElseThrow();
        var m = JsonUtils.parseObject(tool.execute(
            JsonUtils.parseObject("{\"sector\":\"白酒\",\"limit\":10}")));
        assertEquals(1, m.getInt("count").intValue());
        assertEquals("600519", m.getArray("members").getObject(0).getString("code"));
    }

    @Test
    void emptySectorExplainsHowToFindNames() throws Exception {
        var a = QuotesAbility.withSectorMembers((sector, limit) -> List.of());
        var tool = a.tools(Ability.Bindings.NONE).stream()
            .filter(t -> t.name().equals("get_sector_members")).findFirst().orElseThrow();
        String out = tool.execute(JsonUtils.parseObject("{\"sector\":\"不存在\"}"));
        assertTrue(out.contains("未找到板块"));
        assertTrue(out.contains("get_sector_hot"));
    }
}
