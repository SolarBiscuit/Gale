package com.solarbiscuit.atmosphera.gale.weather;

/** Gale 0.11.0: what {@code ParticleMixin} adds to a particle; {@link ParticleDrift} sets the response of light ones. */
public interface DriftingParticle {
    /** How much of the wind the particle takes (0 = none, the default). */
    void gale$setWindResponse(float response);
}
