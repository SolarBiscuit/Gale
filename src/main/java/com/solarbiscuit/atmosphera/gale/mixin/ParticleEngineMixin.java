package com.solarbiscuit.atmosphera.gale.mixin;

import com.solarbiscuit.atmosphera.gale.weather.ParticleDrift;
import net.minecraft.client.particle.Particle;
import net.minecraft.client.particle.ParticleEngine;
import net.minecraft.core.particles.ParticleOptions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Gale 0.11.0: notes a new particle's type, so {@link ParticleDrift} knows whether the wind carries it. */
@Mixin(ParticleEngine.class)
public abstract class ParticleEngineMixin {
    @Inject(method = "makeParticle", at = @At("RETURN"), require = 0)
    private void gale$made(ParticleOptions options, double x, double y, double z, double dx, double dy, double dz,
                           CallbackInfoReturnable<Particle> cir) {
        Particle particle = cir.getReturnValue();
        if (particle != null) {
            ParticleDrift.made(particle, options.getType());
        }
    }
}
