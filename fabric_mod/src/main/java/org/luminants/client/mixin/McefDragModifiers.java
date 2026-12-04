package org.luminants.client.mixin;

import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;

/** Pure AWT modifier conversion, kept outside the transformed MCEF class. */
public final class McefDragModifiers {
    private McefDragModifiers() { }

    public static int compose(int original, int button) {
        // MCEF converts GLFW's supported buttons to these three AWT constants.
        return original | switch (button) {
            case MouseEvent.BUTTON1 -> InputEvent.BUTTON1_DOWN_MASK;
            case MouseEvent.BUTTON2 -> InputEvent.BUTTON2_DOWN_MASK;
            case MouseEvent.BUTTON3 -> InputEvent.BUTTON3_DOWN_MASK;
            default -> 0;
        };
    }
}
