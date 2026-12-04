package org.luminants.client;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SettingsUiPolicyTest {
    @Test void responsiveCentralColumnRemainsUsable() {
        assertEquals(58, SettingsLayout.columnPercent(1920));
        assertEquals(58, SettingsLayout.columnPercent(900));
        assertEquals(70, SettingsLayout.columnPercent(800));
        assertEquals(95, SettingsLayout.columnPercent(640));
        assertTrue(SettingsLayout.tabWidth(640) * 4 <= 640);
        assertTrue(SettingsLayout.tabWidth(1920) * 4 <= 1920 * .58);
        assertTrue(SettingsLayout.blurQuality("LOW") < SettingsLayout.blurQuality("MEDIUM"));
        assertTrue(SettingsLayout.blurQuality("HIGH") > SettingsLayout.blurQuality("MEDIUM"));
    }

    @Test void dropdownConsumesEscapeBeforeFullscreenOrScreen() {
        assertEquals(SettingsInputPolicy.Escape.CLOSE_DROPDOWN,
                SettingsInputPolicy.onEscape(true, true, true));
        assertEquals(SettingsInputPolicy.Escape.REVERT_FULLSCREEN,
                SettingsInputPolicy.onEscape(false, true, true));
        assertEquals(SettingsInputPolicy.Escape.CLOSE_LEAVE_DIALOG,
                SettingsInputPolicy.onEscape(false, false, true));
        assertEquals(SettingsInputPolicy.Escape.CLOSE_SETTINGS,
                SettingsInputPolicy.onEscape(false, false, false));
    }
}
