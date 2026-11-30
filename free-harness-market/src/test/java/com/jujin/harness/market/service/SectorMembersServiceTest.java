package com.jujin.harness.market.service;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 板块成分解析与名称匹配（纯函数，不打网络）。 */
class SectorMembersServiceTest {

    @Test
    void parsesBoards() {
        var root = JsonUtils.parseObject(
            "{\"data\":{\"diff\":[{\"f12\":\"BK0475\",\"f14\":\"半导体\"},{\"f12\":\"BK0800\",\"f14\":\"人工智能\"}]}}");
        var boards = SectorMembersService.parseBoards(root, "concept");
        assertEquals(2, boards.size());
        assertEquals("BK0475", boards.get(0).code());
        assertEquals("半导体", boards.get(0).name());
    }

    @Test
    void parsesMembersAndCaps() {
        var root = JsonUtils.parseObject(
            "{\"data\":{\"diff\":[{\"f12\":\"600519\",\"f14\":\"贵州茅台\",\"f2\":1460.0,\"f3\":1.23},"
                + "{\"f12\":\"000858\",\"f14\":\"五粮液\",\"f2\":120.5,\"f3\":-0.45}]}}");
        var all = SectorMembersService.parseMembers(root, 10);
        assertEquals(2, all.size());
        assertEquals("600519", all.get(0).code());
        assertEquals(1460.0, all.get(0).price(), 1e-9);
        assertEquals(1, SectorMembersService.parseMembers(root, 1).size());
    }

    @Test
    void matchesExactThenPartialShortest() {
        var boards = List.of(
            new SectorMembersService.Board("BK1", "半导体", "concept"),
            new SectorMembersService.Board("BK2", "半导体设备", "concept"),
            new SectorMembersService.Board("BK3", "人工智能", "concept"));
        assertEquals("BK1", SectorMembersService.match(boards, "半导体"), "精确优先");
        assertEquals("BK1", SectorMembersService.match(boards, "半导体设"), "包含匹配取最短名称");
        assertEquals("BK3", SectorMembersService.match(boards, "人工智能"));
        assertNull(SectorMembersService.match(boards, "不存在"));
        assertNull(SectorMembersService.match(boards, ""));
    }
}
