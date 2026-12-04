package org.luminants.client.mixin;

import net.dimaskama.mcef.impl.MCEFBrowserImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.awt.event.InputEvent;
import java.awt.event.MouseEvent;

/** MCEF 0.3.3 supplies a zero modifier mask for its AWT drag event. */
@Mixin(value = MCEFBrowserImpl.class, remap = false)
public abstract class McefDragModifiersMixin {
    @Shadow private int lastPressedMouseButton;

    @ModifyArg(method = "onMouseMoved", at = @At(value = "INVOKE",
            target = "Ljava/awt/event/MouseEvent;<init>(Ljava/awt/Component;IJIIIIZI)V", ordinal = 1),
            index = 3, remap = false)
    private int luminants$dragButtonMask(int original) {
        return dragModifiers(original, lastPressedMouseButton);
    }

    public static int dragModifiers(int original, int button) {
        // MCEF converts GLFW's supported buttons to these three AWT constants.
        return original | switch (button) {
            case MouseEvent.BUTTON1 -> InputEvent.BUTTON1_DOWN_MASK;
            case MouseEvent.BUTTON2 -> InputEvent.BUTTON2_DOWN_MASK;
            case MouseEvent.BUTTON3 -> InputEvent.BUTTON3_DOWN_MASK;
            default -> 0;
        };
    }
}
