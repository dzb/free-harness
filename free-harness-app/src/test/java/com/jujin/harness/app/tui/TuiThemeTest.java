package com.jujin.harness.app.tui;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TuiThemeTest {

    @Test
    void semanticColorsResolveToAnsiOrNoColor() {
        for (var role : TuiTheme.Role.values()) {
            String ansi = TuiTheme.ansi(role);
            assertNotNull(ansi);
            assertTrue(ansi.isEmpty() || ansi.contains("38;"), role + ": " + ansi);
            assertNotNull(TuiTheme.fg(role));
            assertNotNull(TuiTheme.bold(role));
        }
        if (System.getenv("NO_COLOR") != null) {
            assertTrue(TuiTheme.BODY.isEmpty(), "NO_COLOR 时必须退化为无颜色");
        } else {
            assertFalse(TuiTheme.BODY.isEmpty(), "默认应启用颜色");
        }
    }

    @Test
    void defaultPromptHidesDefaultAccountSuffix() {
        assertEquals("local", new TuiMain("http://localhost:1").promptLabel());
    }
}
