package com.jujin.harness.kernel;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** 面板数据修订号：缺失 r0、递增、坏内容回落。 */
class FactorPanelRevisionTest {

    @TempDir
    Path tmp;

    @Test
    void missingFileIsR0() {
        assertEquals("r0", FactorPanelRevision.current(tmp));
    }

    @Test
    void bumpIncrementsAndPersists() {
        assertEquals("r1", FactorPanelRevision.bump(tmp));
        assertEquals("r1", FactorPanelRevision.current(tmp));
        assertEquals("r2", FactorPanelRevision.bump(tmp));
        assertEquals("r2", FactorPanelRevision.current(tmp));
    }

    @Test
    void invalidContentFallsBackThenBumps() throws Exception {
        Files.createDirectories(tmp);
        Files.writeString(tmp.resolve("factor-panel.revision"), "garbage\n");
        assertEquals("garbage", FactorPanelRevision.current(tmp));
        assertEquals("r1", FactorPanelRevision.bump(tmp));
    }
}
