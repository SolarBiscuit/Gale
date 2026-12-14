package com.solarbiscuit.atmosphera.gale.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.LightTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The lightmap's pixels as last uploaded (x: block light, y: sky light), for what Gale draws outside the chunk shaders. */
@Mixin(LightTexture.class)
public interface LightTextureAccessor {
    @Accessor("lightPixels")
    NativeImage gale$lightPixels();
}
