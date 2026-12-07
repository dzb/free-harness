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
    void classicPaletteRestoresOriginal256ColorsAndCanSwitchBack() {
        try {
            assertTrue(TuiTheme.setTheme("classic"));
            assertEquals("classic", TuiTheme.themeId());
            if (System.getenv("NO_COLOR") == null) {
                assertTrue(TuiTheme.HEADING.contains("38;5;110"), TuiTheme.HEADING);
                assertTrue(TuiTheme.BODY.contains("38;5;250"), TuiTheme.BODY);
                assertTrue(TuiTheme.EMPHASIS.contains("38;5;255"), TuiTheme.EMPHASIS);
            }
        } finally {
            assertTrue(TuiTheme.setTheme("opencode"));
        }
        assertEquals("opencode", TuiTheme.themeId());
        assertTrue(TuiTheme.isTheme("classic"));
        assertFalse(TuiTheme.setTheme("not-a-theme"));
    }

    @Test
    void defaultPromptHidesDefaultAccountSuffix() {
        assertEquals("local", new TuiMain("http://localhost:1").promptLabel());
    }
}
