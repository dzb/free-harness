package com.jujin.harness.app;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

/** 构建标记必须始终可读；没有生成资源时回退 dev，而不是 null/启动失败。 */
class BuildInfoTest {

    @Test
    void exposesStableFields() {
        BuildInfo info = BuildInfo.current();
        assertNotNull(info);
        assertFalse(info.version().isBlank());
        assertFalse(info.commit().isBlank());
        assertFalse(info.branch().isBlank());
        assertNotNull(info.builtAt());
        assertNotNull(info.javaVersion());
    }
}
