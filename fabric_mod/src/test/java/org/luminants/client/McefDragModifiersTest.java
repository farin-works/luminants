package org.luminants.client;

import org.junit.jupiter.api.Test;
import org.luminants.client.mixin.McefDragModifiers;
import org.luminants.client.mixin.McefDragModifiersMixin;

import java.awt.Canvas;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.lang.reflect.Modifier;

import static org.junit.jupiter.api.Assertions.*;

class McefDragModifiersTest {
    @Test void awtDragRetainsButtonInExtendedModifiers() {
        Canvas component = new Canvas();
        for (int button : new int[]{MouseEvent.BUTTON1, MouseEvent.BUTTON2, MouseEvent.BUTTON3}) {
            int modifiers = McefDragModifiers.compose(InputEvent.SHIFT_DOWN_MASK, button);
            MouseEvent event = new MouseEvent(component, MouseEvent.MOUSE_DRAGGED, 0,
                    modifiers, 5, 7, 0, false, button);
            assertEquals(InputEvent.getMaskForButton(button) | InputEvent.SHIFT_DOWN_MASK, event.getModifiersEx());
        }
        assertEquals(0, McefDragModifiers.compose(0, MouseEvent.NOBUTTON));
    }

    @Test void mixinHasNoNonPrivateStaticHelperMethods() {
        // Mixin rejects non-private static methods during target transformation.
        // Unit tests passed previously because they never applied this mixin.
        for (var method : McefDragModifiersMixin.class.getDeclaredMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                assertTrue(Modifier.isPrivate(method.getModifiers()), method.toString());
            }
        }
    }
}
