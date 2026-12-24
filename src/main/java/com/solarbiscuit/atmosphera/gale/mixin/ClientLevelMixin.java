package com.solarbiscuit.atmosphera.gale.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.solarbiscuit.atmosphera.gale.indoor.IndoorAir;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** 0.13.0: block changes on the client (packets and the player's own), for the indoor air: a door that opened or closed. */
@Mixin(ClientLevel.class)
public abstract class ClientLevelMixin {
    @Inject(method = "sendBlockUpdated", at = @At("HEAD"))
    private void gale$blockChanged(BlockPos pos, BlockState oldState, BlockState newState, int flags, CallbackInfo ci) {
        // Only the world being played (a mod may tick a second client level), on the render thread.
        Minecraft mc = Minecraft.getInstance();
        if ((Object) this != mc.level) {
            return;
        }
        if (RenderSystem.isOnRenderThread()) {
            IndoorAir.onBlockChanged(pos, oldState, newState);
        } else {
            BlockPos at = pos.immutable();
            mc.execute(() -> IndoorAir.onBlockChanged(at, oldState, newState));
        }
    }
}
