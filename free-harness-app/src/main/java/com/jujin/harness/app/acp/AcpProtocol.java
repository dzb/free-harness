package com.jujin.harness.app.acp;

/** ACP v1 常量与错误码（只读 stdio 宿主）。 */
final class AcpProtocol {

    static final int VERSION = 1;

    static final int PARSE_ERROR = -32700;
    static final int INVALID_REQUEST = -32600;
    static final int METHOD_NOT_FOUND = -32601;
    static final int INVALID_PARAMS = -32602;
    static final int INTERNAL_ERROR = -32603;
    static final int CONCURRENT_PROMPT = -32000;
    static final int CAPABILITY_NOT_SUPPORTED = -32001;
    static final int UNKNOWN_SESSION = -32002;
    static final int NOT_INITIALIZED = -32003;

    static final String METHOD_INITIALIZE = "initialize";
    static final String METHOD_SESSION_NEW = "session/new";
    static final String METHOD_SESSION_PROMPT = "session/prompt";
    static final String METHOD_SESSION_CANCEL = "session/cancel";
    static final String METHOD_SESSION_CLOSE = "session/close";

    private AcpProtocol() {}
}
