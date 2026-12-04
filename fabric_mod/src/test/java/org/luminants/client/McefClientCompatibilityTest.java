package org.luminants.client;

import net.dimaskama.mcef.impl.MCEFApiImpl;
import org.cef.CefClient;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.*;

/** Guard the pinned MCEF field used by our pre-browser JCEF router adapter. */
class McefClientCompatibilityTest {
    @Test void mcefModern033KeepsItsSharedClientBeforeBrowserCreation() throws Exception {
        var field = MCEFApiImpl.class.getDeclaredField("client");
        assertEquals(CefClient.class, field.getType());
        assertTrue(Modifier.isPrivate(field.getModifiers()));
        assertTrue(Modifier.isFinal(field.getModifiers()));
    }
}
