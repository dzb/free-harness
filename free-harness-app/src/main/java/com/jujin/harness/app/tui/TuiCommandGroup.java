package com.jujin.harness.app.tui;

import java.util.Set;

import org.jline.terminal.Terminal;

/** 一条命令域（B5d）：声明命令名并处理 /xxx 行。 */
interface TuiCommandGroup {

    /** 本组负责的命令（含别名）。 */
    Set<String> commands();

    /** 处理一行命令；parts = line.split("\\s+", 4)。 */
    void handle(String[] parts, Terminal terminal) throws Exception;
}
