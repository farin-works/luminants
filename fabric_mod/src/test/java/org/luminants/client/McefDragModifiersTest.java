package org.luminants.client;

import org.junit.jupiter.api.Test;
import org.luminants.client.input.McefDragModifiers;
import org.luminants.client.mixin.McefDragModifiersMixin;
import com.google.gson.JsonParser;

import java.awt.Canvas;
import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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

    @Test void helperCannotResideInsideDeclaredMixinPackage() throws Exception {
        // The Fabric runtime rejects class loading of any non-mixin helper in
        // the package configured as the Mixin transformer namespace. A plain
        // Java unit test used to miss this exact crash at the first mouseMoved.
        try (var stream = getClass().getClassLoader().getResourceAsStream("luminants.mixins.json")) {
            assertNotNull(stream, "Mixin configuration must be present on the test classpath");
            var config = JsonParser.parseReader(new InputStreamReader(stream, StandardCharsets.UTF_8)).getAsJsonObject();
            String mixinPackage = config.get("package").getAsString();
            String helperPackage = McefDragModifiers.class.getPackageName();
            assertFalse(helperPackage.equals(mixinPackage) || helperPackage.startsWith(mixinPackage + "."),
                    "Runtime helper " + McefDragModifiers.class.getName() + " is inside restricted Mixin package " + mixinPackage);
            assertEquals("org.luminants.client.mixin", McefDragModifiersMixin.class.getPackageName());
        }
    }
}
