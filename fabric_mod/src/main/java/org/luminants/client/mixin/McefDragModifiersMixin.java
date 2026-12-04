package org.luminants.client.mixin;

import net.dimaskama.mcef.impl.MCEFBrowserImpl;
import org.luminants.client.input.McefDragModifiers;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** MCEF 0.3.3 supplies a zero modifier mask for its AWT drag event. */
@Mixin(value = MCEFBrowserImpl.class, remap = false)
public abstract class McefDragModifiersMixin {
    @Shadow private int lastPressedMouseButton;

    @ModifyArg(method = "onMouseMoved", at = @At(value = "INVOKE",
            target = "Ljava/awt/event/MouseEvent;<init>(Ljava/awt/Component;IJIIIIZI)V", ordinal = 1),
            index = 3, remap = false)
    private int luminants$dragButtonMask(int original) {
        return McefDragModifiers.compose(original, lastPressedMouseButton);
    }
}
