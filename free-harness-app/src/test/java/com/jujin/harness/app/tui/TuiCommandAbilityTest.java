package com.jujin.harness.app.tui;

import com.jujin.harness.agent.ability.Ability;
import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 对话侧 TUI 只读视图工具：存在、只读、未知命令有清晰指路。 */
class TuiCommandAbilityTest {

    @Test
    void exposesReadOnlyCommandToolAndRejectsUnknownView() throws Exception {
        var tool = new TuiCommandAbility().tools(Ability.Bindings.NONE).get(0);
        assertEquals("tui_command", tool.name());
        assertTrue(tool.readOnly());
        String out = tool.execute(JsonUtils.parseObject(
            "{\"command\":\"not_a_view\"}"));
        assertTrue(out.contains("不支持的只读视图"), out);
        assertTrue(out.contains("run_diagnosis"), out);
    }
}
