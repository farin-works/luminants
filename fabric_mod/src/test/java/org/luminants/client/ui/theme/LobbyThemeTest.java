package org.luminants.client.ui.theme;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LobbyThemeTest {
    @Test void rankPaletteMatchesTheCanonicalDesign() {
        assertEquals(0xff545d6c, LobbyTheme.rankColor("CADET",750,false));
        assertEquals(0xff7c8ca3, LobbyTheme.rankColor("CADET",870,false));
        assertEquals(0xffacbed1, LobbyTheme.rankColor("CADET",970,false));
        assertEquals(0xff68ad85, LobbyTheme.rankColor("ASPIRANT",1200,false));
        assertEquals(0xff866cdf, LobbyTheme.rankColor("COMBATANT",1650,false));
        assertEquals(0xfff2bd50, LobbyTheme.rankColor("RADIANT",2050,false));
        assertEquals(LobbyTheme.MUTED, LobbyTheme.rankColor("RADIANT",2050,true));
    }
}
