package org.luminants.client.mixin;

import net.dimaskama.mcef.impl.MCEFApiImpl;
import org.cef.CefClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Minimal adapter for MCEF Modern 0.3.3: its public API creates the native
 * browser immediately but does not expose the shared CefClient beforehand.
 * Registering CefMessageRouter after createBrowser is too late for the initial
 * renderer context. The pinned implementation has a final `client` field.
 */
@Mixin(value = MCEFApiImpl.class, remap = false)
public interface McefClientAccessor {
    @Accessor(value = "client", remap = false)
    CefClient luminants$getCefClient();
}
