package org.waste.of.time.fabric.mixin;

import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.waste.of.time.fabric.ServuxSync;

/** Litematica owns its Servux channel, so read the replies from it. */
@Pseudo
@Mixin(targets = "fi.dy.masa.litematica.network.ServuxLitematicaHandler", remap = false)
public class LitematicaServuxMixin {
    @Inject(method = "decodeClientData", at = @At("HEAD"), require = 0, remap = false)
    private void worldtools$onServuxData(Identifier channel, @Coerce Object data, CallbackInfo ci) {
        ServuxSync.onLitematicaPacket(data);
    }
}
