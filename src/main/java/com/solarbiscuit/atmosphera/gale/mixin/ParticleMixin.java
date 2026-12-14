package com.solarbiscuit.atmosphera.gale.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import com.solarbiscuit.atmosphera.gale.weather.DriftingParticle;
import com.solarbiscuit.atmosphera.gale.weather.ParticleDrift;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.particle.Particle;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/**
 * Gale 0.11.0: a light particle's step gets the wind's on top ({@link ParticleDrift}). {@code move} is what every vanilla
 * particle calls with its own step once per tick, also those that replace {@code tick}. Optional ({@code require = 0}).
 */
@Mixin(Particle.class)
public abstract class ParticleMixin implements DriftingParticle {
    @Shadow
    @Final
    protected ClientLevel level;
    @Shadow
    protected double x;
    @Shadow
    protected double y;
    @Shadow
    protected double z;
    @Shadow
    protected boolean onGround;

    @Unique
    private float gale$response;
    @Unique
    private float gale$driftX;
    @Unique
    private float gale$driftZ;
    /** Counts down to the next reading; starts spread over four ticks, so a burst does not read all at once. */
    @Unique
    private int gale$wait;

    @Override
    public void gale$setWindResponse(float response) {
        this.gale$response = response;
        this.gale$wait = System.identityHashCode(this) & 3;
    }

    @ModifyVariable(method = "move(DDD)V", at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 0)
    private double gale$driftX(double dx) {
        if (this.gale$response <= 0f) {
            return dx;
        }
        if (this.onGround || !RenderSystem.isOnRenderThread()) {
            this.gale$driftX = 0f;
            this.gale$driftZ = 0f;
            return dx;
        }
        if (--this.gale$wait < 0 && ParticleDrift.read(this.level, this.x, this.y, this.z, this.gale$response)) {
            this.gale$wait = 3;
            // Halfway to the new value each time, so a fresh particle picks the wind up instead of starting at speed.
            this.gale$driftX += (ParticleDrift.outX - this.gale$driftX) * 0.5f;
            this.gale$driftZ += (ParticleDrift.outZ - this.gale$driftZ) * 0.5f;
        }
        return dx + this.gale$driftX;
    }

    @ModifyVariable(method = "move(DDD)V", at = @At("HEAD"), argsOnly = true, ordinal = 2, require = 0)
    private double gale$driftZ(double dz) {
        return this.gale$response <= 0f ? dz : dz + this.gale$driftZ;
    }
}
