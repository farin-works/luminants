package org.luminants.client.ui.animation;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.luminants.client.ui.animation.StartupSequence.Stage.*;

class StartupSequenceTest {
    private static final long S = 1_000_000_000L;
    @Test void verifiedSessionStillRequiresMinimumAndReveal() {
        var sequence = new StartupSequence(0);
        assertEquals(AUTHORIZING, sequence.update(true,false,false,false,4*S-1));
        assertFalse(sequence.shown());
        assertEquals(REVEALING, sequence.update(true,false,false,false,4*S));
        assertEquals(0f,sequence.reveal(4*S));
        assertEquals(.5f,sequence.reveal(4*S+220_000_000),.0001f);
        assertEquals(READY, sequence.update(true,false,false,false,4*S+440_000_000));
        assertTrue(sequence.shown());
    }
    @Test void slowAuthorizationNeverRevealsEarly() {
        var sequence = new StartupSequence(0);
        assertEquals(AUTHORIZING,sequence.update(false,false,false,false,20*S));
        assertEquals(REVEALING,sequence.update(true,false,false,false,21*S));
        assertFalse(sequence.shown());
    }
    @Test void reducedMotionSkipsRevealButNotMinimum() {
        var sequence = new StartupSequence(0);
        assertEquals(AUTHORIZING,sequence.update(true,false,false,true,3*S));
        assertEquals(READY,sequence.update(true,false,false,true,4*S));
        assertEquals(1f,sequence.reveal(4*S));
    }
    @Test void connectionLossDuringRevealRequiresFreshReveal() {
        var sequence = new StartupSequence(0);
        assertEquals(REVEALING,sequence.update(true,false,false,false,4*S));
        assertEquals(RECONNECTING,sequence.update(false,false,true,false,4*S+200_000_000));
        assertEquals(REVEALING,sequence.update(true,false,false,false,8*S));
        assertEquals(0f,sequence.reveal(8*S));
        assertFalse(sequence.shown());
    }
    @Test void reconnectAfterLobbyDoesNotRestartAuthorization() {
        var sequence = new StartupSequence(0);
        assertEquals(READY,sequence.update(true,false,false,true,4*S));
        assertEquals(RECONNECTING,sequence.update(false,false,true,false,5*S));
        assertTrue(sequence.shown());
        assertEquals(ERROR,sequence.update(false,true,false,false,6*S));
        assertEquals(READY,sequence.update(true,false,false,false,7*S));
    }
}
