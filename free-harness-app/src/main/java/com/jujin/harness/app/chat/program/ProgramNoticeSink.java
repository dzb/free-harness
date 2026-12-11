package com.jujin.harness.app.chat.program;

/** 程序通知出口（C7a 只定义；生产者接入在后续切片）。 */
public interface ProgramNoticeSink {

    void emit(ProgramNotice notice);
}
