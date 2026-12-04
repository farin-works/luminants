package org.luminants.client.ui.screen;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.luminants.client.ui.screen.LobbyNavigation.Tab.*;

class LobbyNavigationTest {
    @Test void startupCannotNavigateToAnyOtherTab() {
        var navigation = new LobbyNavigation();
        for (var tab : LobbyNavigation.Tab.values())
            assertFalse(navigation.navigate(tab,false,false));
        assertEquals(PLAY,navigation.current());
    }
    @Test void navigatesOnlyWhenUnblockedAndChangesTab() {
        var navigation = new LobbyNavigation();
        assertTrue(navigation.navigate(PROFILE,true,false));
        assertFalse(navigation.navigate(PROFILE,true,false));
        assertFalse(navigation.navigate(SETTINGS,true,true));
        assertEquals(PROFILE,navigation.current());
        assertTrue(navigation.navigate(SETTINGS,true,false));
        assertFalse(navigation.navigate(PLAY,true,true));
        assertTrue(navigation.navigate(PLAY,true,false));
    }
    @Test void startupEnforcementRestoresPlayOnlyBeforeFirstReveal() {
        var navigation = new LobbyNavigation();
        assertTrue(navigation.navigate(SETTINGS,true,false));
        navigation.enforceStartup(true);
        assertEquals(SETTINGS,navigation.current());
        navigation.enforceStartup(false);
        assertEquals(PLAY,navigation.current());
    }
}
