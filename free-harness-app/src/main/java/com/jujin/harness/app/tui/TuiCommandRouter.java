package com.jujin.harness.app.tui;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jline.terminal.Terminal;

/** 命令分发（B5d）：命令 → 分组；未知命令提示与原实现一致。 */
final class TuiCommandRouter {

    private final Map<String, TuiCommandGroup> byCommand = new LinkedHashMap<>();
    private final List<String> order;

    TuiCommandRouter(List<TuiCommandGroup> groups, List<String> order) {
        for (TuiCommandGroup group : groups) {
            for (String cmd : group.commands()) {
                var previous = byCommand.putIfAbsent(cmd, group);
                if (previous != null) {
                    throw new IllegalArgumentException("命令重复注册: " + cmd);
                }
            }
        }
        for (String cmd : order) {
            if ("/quit".equals(cmd)) continue;   // 退出由主循环处理，不进路由
            if (!byCommand.containsKey(cmd)) {
                throw new IllegalArgumentException("命令未注册到任何分组: " + cmd);
            }
        }
        this.order = List.copyOf(order);
    }

    /** 补全用命令清单（保持原 COMMANDS 顺序）。 */
    List<String> commands() {
        return order;
    }

    /** 分发一条命令（不含 /quit；调用方已按原逻辑处理退出）。 */
    void route(String command, String[] parts, Terminal terminal) throws Exception {
        TuiCommandGroup group = byCommand.get(command);
        if (group == null) {
            TuiTerminal.hint(terminal, "未知命令 " + command + " — /help 查看");
            return;
        }
        group.handle(parts, terminal);
    }
}
