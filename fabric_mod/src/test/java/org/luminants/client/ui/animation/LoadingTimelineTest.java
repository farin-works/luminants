package org.luminants.client.ui.animation;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.luminants.client.ui.animation.LoadingTimeline.TextPhase.*;

class LoadingTimelineTest {
    private static LoadingTimeline.Frame at(long ms) { return LoadingTimeline.sample(ms*1_000_000,false); }
    @Test void textAppearsThenFadesAndTransitionsToSessionCheck() {
        assertEquals(AUTHORIZATION,at(0).phase());
        assertEquals(0,at(0).textOpacity());
        assertTrue(at(140).textOpacity()>0 && at(140).textOpacity()<1);
        assertEquals(1,at(280).textOpacity());
        assertTrue(at(1260).textOpacity()<1);
        assertEquals(SESSION_CHECK,at(1400).phase());
        assertEquals(0,at(1400).textOpacity());
        assertEquals(1,at(1680).textOpacity());
        assertEquals(SESSION_CHECK,at(20_000).phase());
    }
    @Test void geometryCollapsesSweepsAndReassemblesEvery3400ms() {
        assertEquals(1,at(0).scale());
        assertEquals(.055f,at(2050).scale(),.001f);
        assertTrue(at(2100).seed()>0);
        assertTrue(at(2490).bars()>0);
        assertTrue(at(2700).traces()>0);
        assertEquals(1,at(2820).scale(),.001f);
        assertEquals(at(0).scale(),at(3400).scale());
        assertEquals(at(0).mark(),at(3400).mark());
    }
    @Test void reducedMotionKeepsMarkStillButAdvancesText() {
        var first = LoadingTimeline.sample(0,true);
        var later = LoadingTimeline.sample(2_000_000_000L,true);
        assertEquals(AUTHORIZATION,first.phase());
        assertEquals(SESSION_CHECK,later.phase());
        assertEquals(1,later.textOpacity());
        assertEquals(0,later.textOffset());
        assertEquals(first.scale(),later.scale());
        assertEquals(first.time(),later.time());
    }
}
