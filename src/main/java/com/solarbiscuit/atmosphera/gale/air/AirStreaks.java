package com.solarbiscuit.atmosphera.gale.air;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.mixin.LightTextureAccessor;
import com.solarbiscuit.atmosphera.gale.waving.Puffs;
import com.solarbiscuit.atmosphera.gale.wind.Breeze;
import com.solarbiscuit.atmosphera.gale.wind.GaleWind;
import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.client.CameraFluid;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.feature.ModuleToggled;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GlScratch;
import com.solarbiscuit.atmosphera.lib.gpu.GlStateSnapshot;
import com.solarbiscuit.atmosphera.lib.gpu.GlslPrograms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.PostPasses;
import com.solarbiscuit.atmosphera.lib.gpu.PostProgram;
import com.solarbiscuit.atmosphera.lib.gpu.RenderTargets;
import com.solarbiscuit.atmosphera.lib.gpu.SceneTextures;
import com.solarbiscuit.atmosphera.lib.gpu.NativeMemory;
import com.solarbiscuit.atmosphera.lib.options.AtmosReload;
import com.solarbiscuit.atmosphera.lib.util.AtmosMath;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import com.solarbiscuit.atmosphera.lib.wind.Wind;
import com.solarbiscuit.atmosphera.lib.wind.WindVector;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.AbstractMinecart;
import net.minecraft.world.entity.vehicle.Boat;
import net.minecraft.world.level.material.FogType;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL14C;
import org.lwjgl.opengl.GL20C;

import java.nio.FloatBuffer;
import java.util.SplittableRandom;

/**
 * Gale 0.11.0 "Visible wind": streaks in the air.
 * <ul>
 *   <li><b>Wind streaks:</b> in a breeze, long faint lines cross open land near the camera; some curl into a loop, and
 *   some ride on the local gusts ({@link Puffs}).</li>
 *   <li><b>Streaks at speed:</b> lines of still air rush past a player who glides or moves fast through the air.</li>
 *   <li><b>Spindrift:</b> wisps of snow and sand along the ground ({@link Spindrift} places them).</li>
 * </ul>
 * All are items of one pool ({@link AirItems}), drawn by one instanced draw without vertex buffers, like Stratos's rain:
 * the vertex shader bends a strip along each item's axis and turns it to the camera, the fragment shader fades it into
 * the scene by depth. Nothing is bound or drawn while the pool is empty. Off under a shaderpack (the feature defers) and
 * with Fabulous graphics.
 */
public final class AirStreaks {
    /** Quads along a strip; the loop of a curled wind streak gets about 20 of them. */
    private static final int SEGMENTS = 72;
    private static final int STREAK_MAX = 40;
    private static final int SPEED_MAX = 30;
    /** Speeds (blocks a second) where the streaks at speed start and are full; a glide is about 10 to 35. */
    private static final float SPEED_START = 13f;
    private static final float SPEED_FULL = 32f;

    private static final SplittableRandom RANDOM = new SplittableRandom();
    private static final WindVector WIND = new WindVector();
    // Direct memory the garbage collector owns, kept for the whole game: recorded for the memory report only.
    private static final FloatBuffer ITEMS =
            NativeMemory.adopt(BufferUtils.createFloatBuffer(AirItems.MAX * 8), AirItems.MAX * 32L);
    private static final float[] COLORS = new float[AirItems.KINDS * 4];
    private static final PostProgram PROGRAM = new PostProgram(Gale.LOGGER, "Gale wind streaks", "Gale visible wind",
            () -> AirStreaks.VERTEX, () -> GlslPrograms.header() + AirStreaks.FRAGMENT,
            "u_ViewProj", "u_Items", "u_View", "u_Depth", "u_Color")
            .early(() -> AirStreaks.feature != null && AirStreaks.feature.isActive()); // 0.14.8: on the title screen, not at the first gust
    private static AtmosFeature feature;
    private static int vao;
    /** {@code System.nanoTime()} of the last frame that moved the items. */
    private static long movedAt;
    private static double streaksDue;
    private static double speedDue;
    /** The player's velocity in blocks a second, eased over a few ticks. */
    private static float velX;
    private static float velY;
    private static float velZ;

    private AirStreaks() {
    }

    public static void register() {
        feature = AtmosFeature.builder(Gale.MOD_ID, "visible_wind")
                .provides(Capability.POST_PROCESS)
                .uses(AtmosFeature.Uses.WORLD_PASS)
                .requiresGl(3, 3)
                .enabledWhen(() -> GaleConfig.streaks.get() || GaleConfig.speedStreaks.get() || GaleConfig.spindrift.get())
                .register();
        PostPasses.register(feature, PostPasses.Stage.CLOUDS, 30, "gale_streaks", AirStreaks::render);
        AtmosReload.register(Gale.MOD_ID, AirStreaks::release);
        AtmosClient.onLeaveLevel(AirStreaks::clear);
        MinecraftForge.EVENT_BUS.addListener((ModuleToggled e) -> {
            if (e.is(Gale.MOD_ID) && !e.enabled()) {
                clear();
                release();
            }
        });
    }

    private static void clear() {
        AirItems.clear();
        velX = velY = velZ = 0f;
        streaksDue = speedDue = 0.0;
    }

    /** Frees the program (the lib's shader reload, or Gale switched off); the next draw compiles it again. */
    private static void release() {
        PROGRAM.release();
        if (vao != 0) {
            GpuResources.deleteVertexArray(vao);
            vao = 0;
        }
    }

    private static void render(PostPasses.Context ctx) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null || PROGRAM.failed() || Minecraft.useShaderTransparency()) {
            return;
        }
        long now = System.nanoTime();
        if (now - movedAt > 1_000_000_000L) {
            clear(); // 0.14.4 (GALE-011): after Fabulous graphics or all options off, the old items hung where they had stopped
        }
        movedAt = now;
        Vec3 camera = ctx.camera();
        double dt = Math.min(0.1, Math.max(0.0, AtmosClock.deltaSeconds()));
        if (dt > 0.0) {
            AirItems.step((float) dt);
            Wind.global(level, ctx.partialTick(), WIND);
            windStreaks(level, camera, dt);
            Spindrift.step(level, camera, dt, WIND);
            speedStreaks(mc, camera, dt, ctx.partialTick());
        }
        if (AirItems.count() == 0 || CameraFluid.get() != FogType.NONE) {
            return;
        }
        draw(ctx, camera);
    }

    /** Keeps as many wind streaks in the air as the breeze asks for. */
    private static void windStreaks(ClientLevel level, Vec3 camera, double dt) {
        float breeze = Breeze.level();
        if (!GaleConfig.streaks.get() || breeze <= 0.02f) {
            streaksDue = 0.0;
            return;
        }
        double target = Math.min(STREAK_MAX, 20.0 * GaleConfig.streakAmount.get() * breeze);
        // A streak lives about 4 s; a few tries fail (no sky, too high or low), so ask for a little more.
        streaksDue = Math.min(streaksDue + dt * target / 3.0, 3.0);
        while (streaksDue >= 1.0) {
            streaksDue -= 1.0;
            if (AirItems.count(AirItems.STREAK) < target) {
                startStreak(level, camera, breeze);
            }
        }
    }

    private static void startStreak(ClientLevel level, Vec3 camera, float breeze) {
        double x;
        double z;
        double y;
        double speed = 2.0 + 4.0 * Breeze.drive();
        int puff = RANDOM.nextInt(Puffs.MAX * 2);
        double angle = RANDOM.nextDouble() * Math.PI * 2.0;
        if (puff < Puffs.MAX && Puffs.live(puff)) {
            // On a local gust: just over the grass or canopy, at the gust's own speed.
            double r = Math.sqrt(RANDOM.nextDouble()) * 0.7 * Puffs.radius(puff);
            x = Puffs.x(puff) + Math.cos(angle) * r;
            z = Puffs.z(puff) + Math.sin(angle) * r;
            y = Puffs.y(puff) + 0.5 + 1.3 * RANDOM.nextDouble();
            speed = Puffs.speed();
        } else {
            double r = 5.0 + Math.sqrt(RANDOM.nextDouble()) * 23.0;
            x = camera.x + Math.cos(angle) * r;
            z = camera.z + Math.sin(angle) * r;
            int surface = GaleWind.surface(level, Mth.floor(x), Mth.floor(z));
            if (surface == GaleWind.NO_SURFACE) {
                return;
            }
            double u = RANDOM.nextDouble();
            // Most are low over the land; seen from high up (a tower, a glide) they are around the camera instead.
            y = camera.y - surface > 14.0 ? camera.y + (RANDOM.nextDouble() - 0.6) * 14.0 : surface + 1.3 + 6.0 * u * u;
        }
        if (Math.abs(y - camera.y) > 18.0) {
            return; // also under ground: the land is far above a cave
        }
        double length = 5.0 + 5.0 * RANDOM.nextDouble() + 3.0 * breeze;
        double veer = (RANDOM.nextDouble() - 0.5) * 0.25;
        double dirX = WIND.dirX - WIND.dirZ * veer;
        double dirZ = WIND.dirZ + WIND.dirX * veer;
        double rise = (RANDOM.nextDouble() - 0.4) * 0.12;
        // The line itself runs along the axis during its life (the shader's window), on top of this drift.
        double life = (3.0 + 2.0 * RANDOM.nextDouble()) / (0.7 + 0.6 * Breeze.drive());
        AirItems.add(AirItems.STREAK, x, y, z, dirX * speed * 0.6, rise * speed * 0.6, dirZ * speed * 0.6,
                dirX * length, rise * length, dirZ * length, life, 0.45 + 0.55 * breeze);
    }

    /** Lines of still air for the player to rush past. */
    private static void speedStreaks(Minecraft mc, Vec3 camera, double dt, float partial) {
        LocalPlayer player = mc.player;
        float tx = 0f;
        float ty = 0f;
        float tz = 0f;
        if (player != null && GaleConfig.speedStreaks.get() && mc.getCameraEntity() == player && rushes(player)) {
            Entity mover = player.getRootVehicle();
            tx = (float) ((mover.getX() - mover.xo) * 20.0);
            ty = (float) ((mover.getY() - mover.yo) * 20.0);
            tz = (float) ((mover.getZ() - mover.zo) * 20.0);
            if (tx * tx + ty * ty + tz * tz > 120f * 120f) {
                tx = ty = tz = 0f; // a teleport
            }
        }
        velX = AtmosMath.approach(velX, tx, (float) dt, 0.2f);
        velY = AtmosMath.approach(velY, ty, (float) dt, 0.2f);
        velZ = AtmosMath.approach(velZ, tz, (float) dt, 0.2f);
        float speed = Mth.sqrt(velX * velX + velY * velY + velZ * velZ);
        // Vanilla's "Distortion Effects" slider, for players whom rushing lines make unwell.
        double amount = AtmosMath.smoothstep(SPEED_START, SPEED_FULL, speed) * mc.options.screenEffectScale().get();
        if (amount <= 0.01 || player == null) {
            speedDue = 0.0;
            return;
        }
        double dx = velX / speed;
        double dy = velY / speed;
        double dz = velZ / speed;
        // Two directions across the motion.
        double flat = Math.sqrt(dx * dx + dz * dz);
        double hx = flat > 0.05 ? -dz / flat : 1.0;
        double hz = flat > 0.05 ? dx / flat : 0.0;
        double vx = -hz * dy;
        double vy = hz * dx - hx * dz;
        double vz = hx * dy;
        double target = SPEED_MAX * (0.35 + 0.65 * amount);
        double life = 26.0 / speed;
        speedDue = Math.min(speedDue + dt * target / life, 6.0);
        Vec3 eye = player.getEyePosition(partial);
        while (speedDue >= 1.0) {
            speedDue -= 1.0;
            if (AirItems.count(AirItems.SPEED) >= SPEED_MAX) {
                continue;
            }
            double angle = RANDOM.nextDouble() * Math.PI * 2.0;
            double r = 1.8 + 3.4 * RANDOM.nextDouble();
            double ch = Math.cos(angle) * r;
            double cv = Math.sin(angle) * r;
            double ahead = 12.0 + 6.0 * RANDOM.nextDouble();
            double length = 1.4 + 1.8 * RANDOM.nextDouble();
            AirItems.add(AirItems.SPEED, eye.x + dx * ahead + hx * ch + vx * cv, eye.y + dy * ahead + vy * cv,
                    eye.z + dz * ahead + hz * ch + vz * cv, 0.0, 0.0, 0.0, dx * length, dy * length, dz * length, life, amount);
        }
    }

    /** Gliding, falling or carried through the air; not creative or spectator flight, boats, minecarts or water. */
    private static boolean rushes(LocalPlayer player) {
        if (player.isSpectator() || player.getAbilities().flying) {
            return false;
        }
        Entity mover = player.getRootVehicle();
        return !mover.onGround() && !mover.isInWater() && !mover.isInLava() && !(mover instanceof Boat)
                && !(mover instanceof AbstractMinecart);
    }

    private static void draw(PostPasses.Context ctx, Vec3 camera) {
        RenderTargets.Scene scene = RenderTargets.scene();
        if (!scene.usable() || !PROGRAM.ready()) {
            return;
        }
        if (vao == 0) {
            vao = GpuResources.vertexArray("Gale wind streaks");
        }
        FrameUniforms.update(AtmosClient.frame());
        GlStateSnapshot saved = GlStateSnapshot.save();
        try {
            if (!RenderTargets.bindColorOnly(scene)) {
                return;
            }
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, scene.depthTexture());
            GlCalls.useProgram(PROGRAM.id());
            GL20C.glUniformMatrix4fv(PROGRAM.u(0), false, GlScratch.mat4(ctx.viewProjection()));
            AirItems.pack(ITEMS, camera);
            GL20C.glUniform4fv(PROGRAM.u(1), ITEMS);
            // Blocks per pixel one block away, the aspect ratio, and this pass's own depth terms: atmos_Proj comes from the
            // terrain renderer's hook and is 0 where that has not run. 0.11.3: the untilted terms, so a hit's camera tilt
            // does not throw the soft edge off.
            GL20C.glUniform4f(PROGRAM.u(2), 2f / (Math.max(Math.abs(ctx.projection().m11()), 1e-3f) * scene.height()),
                    (float) scene.width() / scene.height(), FrameUniforms.depthM22(ctx.projection()),
                    FrameUniforms.depthM32(ctx.projection()));
            GL20C.glUniform1i(PROGRAM.u(3), 12);
            colors();
            GL20C.glUniform4fv(PROGRAM.u(4), COLORS);
            GL11C.glEnable(GL11C.GL_BLEND);
            GL14C.glBlendFuncSeparate(GL11C.GL_SRC_ALPHA, GL11C.GL_ONE_MINUS_SRC_ALPHA, GL11C.GL_ZERO, GL11C.GL_ONE);
            GlCalls.bindVertexArray(vao);
            GlCalls.drawArraysInstanced(GL11C.GL_TRIANGLE_STRIP, 0, 2 * (SEGMENTS + 1), AirItems.count());
            GL11C.glDisable(GL11C.GL_BLEND);
        } finally {
            GL13C.glActiveTexture(GL13C.GL_TEXTURE12);
            GlCalls.bindTexture(GL11C.GL_TEXTURE_2D, 0);
            saved.restore();
            SceneTextures.bind(); // 0.14.6: unit 12 holds the lib's copy of the scene depth for the terrain programs: put it back
        }
    }

    /** The colour of each kind in the light of the moment: the air's own colour for wind, the ground's for spindrift. */
    private static void colors() {
        float[] fog = RenderSystem.getShaderFogColor();
        // The lightmap's own pixel for full sky light and no block light, so that the items are lit exactly like open ground:
        // blue in storms and at night, with the brightness setting, night vision and Lumis's grading included.
        NativeImage lightmap = ((LightTextureAccessor) Minecraft.getInstance().gameRenderer.lightTexture()).gale$lightPixels();
        int sky = lightmap.getPixelRGBA(0, 15);
        float r = (sky & 255) / 255f;
        float g = (sky >> 8 & 255) / 255f;
        float b = (sky >> 16 & 255) / 255f;
        color(AirItems.STREAK, 1f, 1f, 1f, 0.35f, fog, r, g, b);
        color(AirItems.SPEED, 1f, 1f, 1f, 0.35f, fog, r, g, b);
        // A little lighter than the ground the grains came from, or a wisp would not show against it. One factor for all
        // three channels: clamping each by itself would wash the tint out.
        float lift = Math.min(1.18f, 1f / Math.max(Math.max(r, g), Math.max(b, 0.01f)));
        color(AirItems.SNOW, 0.97f, 0.98f, 1f, 0.05f, fog, r * lift, g * lift, b * lift);
        color(AirItems.SAND, 0.90f, 0.83f, 0.67f, 0.10f, fog, r * lift, g * lift, b * lift);
        color(AirItems.RED_SAND, 0.82f, 0.52f, 0.31f, 0.10f, fog, r * lift, g * lift, b * lift);
    }

    private static void color(int kind, float r, float g, float b, float air, float[] fog, float lightR, float lightG,
                              float lightB) {
        int o = kind * 4;
        COLORS[o] = AtmosMath.lerp(r, fog[0], air) * lightR;
        COLORS[o + 1] = AtmosMath.lerp(g, fog[1], air) * lightG;
        COLORS[o + 2] = AtmosMath.lerp(b, fog[2], air) * lightB;
        COLORS[o + 3] = 1f;
    }

    /** A strip along each item's axis, from gl_InstanceID and gl_VertexID alone. */
    static final String VERTEX = """
            #version 330 core
            uniform mat4 u_ViewProj;
            uniform vec4 u_Items[224]; // two per item: centre (camera-relative), age 0..1; axis x length, kind x 1024 + seed + strength
            uniform vec4 u_View;       // x: blocks per pixel one block away, y: aspect ratio, zw: projection [2][2] and [3][2]
            out vec2 v_Uv;             // x: along (blocks), y: across, -1..1
            out float v_Alpha;
            out float v_Age;
            out float v_Seed;
            flat out int v_Kind;

            const float SEGMENTS = 72.0;

            // The bent centre line at s = 0..1. Random shape numbers r, the axis and its two sides (h flat, v up).
            vec3 air_line(float s, int kind, vec3 r, float len, float age, vec3 axis, vec3 h, vec3 v) {
                vec3 p = axis * ((s - 0.5) * len);
                if (kind == 0) {
                    p += h * (0.045 * len * sin(s * 5.0 + r.x * 6.2832 + age * 1.5))
                            + v * (0.03 * len * sin(s * 4.0 + r.y * 6.2832));
                    if (r.z > 0.72) {
                        // A loop in the second half: forward, up, back and down again.
                        float ang = 6.2832 * smoothstep(0.42, 0.72, s);
                        float radius = (0.055 + 0.025 * r.x) * len;
                        p += (axis * sin(ang) + v * (1.0 - cos(ang))) * radius;
                    }
                } else if (kind >= 2) {
                    p += h * (0.12 * sin(s * 5.0 + r.x * 6.2832 + age * 2.5)) + v * (0.07 * sin(s * 6.0 + r.y * 6.2832));
                }
                return p;
            }

            void main() {
                vec4 a = u_Items[2 * gl_InstanceID];
                vec4 b = u_Items[2 * gl_InstanceID + 1];
                int kind = int(b.w / 1024.0);
                float rest = b.w - float(kind) * 1024.0;
                float seed = floor(rest);
                float strength = fract(rest) / 0.99;
                float len = max(length(b.xyz), 1e-3);
                vec3 axis = b.xyz / len;
                vec3 h = cross(axis, vec3(0.0, 1.0, 0.0));
                h = dot(h, h) < 1e-4 ? vec3(1.0, 0.0, 0.0) : normalize(h);
                vec3 v = cross(h, axis);
                vec3 r = fract(seed * vec3(0.61803, 0.75488, 0.56984));
                float age = a.w;

                float s = float(gl_VertexID / 2) / SEGMENTS;
                float side = float(gl_VertexID & 1) * 2.0 - 1.0;
                vec3 p = a.xyz + air_line(s, kind, r, len, age, axis, h, v);
                vec3 ahead = a.xyz + air_line(s + 0.01, kind, r, len, age, axis, h, v) - p;
                float dist = max(length(p), 1e-3);
                // Across the line and the view, so the strip faces the camera.
                vec3 across = cross(ahead, p);
                across = dot(across, across) < 1e-10 ? h : normalize(across);

                float ends = smoothstep(0.0, 0.12, s) * smoothstep(1.0, 0.88, s);
                float half_ = 0.013 + 0.012 * r.y;
                float alpha;
                if (kind == 0) {
                    // A bright part runs along the line during its life.
                    float run = (s - mix(-0.25, 1.25, age)) / 0.3;
                    alpha = 0.34 * exp(-run * run) * ends * smoothstep(0.0, 0.08, age) * smoothstep(1.0, 0.92, age)
                            * smoothstep(2.0, 5.0, dist) * (1.0 - smoothstep(24.0, 33.0, dist));
                } else if (kind == 1) {
                    half_ = 0.010 + 0.008 * r.y;
                    alpha = 0.42 * sin(3.1416 * s) * smoothstep(0.0, 0.15, age) * smoothstep(1.0, 0.85, age)
                            * smoothstep(1.2, 2.6, dist) * (1.0 - smoothstep(14.0, 20.0, dist));
                } else {
                    half_ = (0.2 + 0.26 * r.y) * (0.7 + 0.8 * age);
                    alpha = 0.95 * sin(3.1416 * s) * smoothstep(0.0, 0.25, age) * smoothstep(1.0, 0.5, age)
                            * smoothstep(1.0, 3.0, dist) * (1.0 - smoothstep(16.0, 24.0, dist));
                    // Seen along its length a wisp folds up into a blob: much fainter there.
                    alpha *= mix(0.15, 1.0, smoothstep(0.15, 0.6, length(cross(axis, p / dist))));
                }
                // Never thinner than about a pixel: a thin far line is drawn wider and fainter instead of flickering.
                float least = 0.7 * u_View.x * dist;
                if (half_ < least) {
                    alpha *= max(half_ / least, 0.3);
                    half_ = least;
                }
                vec4 clip = u_ViewProj * vec4(p, 1.0);
                if (kind == 1 && clip.w > 0.0) {
                    // Streaks at speed leave the middle of the view free.
                    alpha *= smoothstep(0.2, 0.65, length(clip.xy / clip.w * vec2(u_View.y, 1.0)));
                }
                v_Uv = vec2(s * len, side);
                v_Alpha = alpha * strength;
                v_Age = age;
                v_Seed = seed;
                v_Kind = kind;
                gl_Position = u_ViewProj * vec4(p + across * (side * half_), 1.0);
            }
            """;

    static final String FRAGMENT = """
            uniform sampler2D u_Depth;
            uniform vec4 u_Color[5];
            uniform vec4 u_View;
            in vec2 v_Uv;
            in float v_Alpha;
            in float v_Age;
            in float v_Seed;
            flat in int v_Kind;
            out vec4 fragColor;

            float air_hash(vec2 c) {
                return fract(sin(dot(c, vec2(12.9898, 78.233))) * 43758.5453);
            }
            float air_noise(vec2 q) {
                vec2 c = floor(q);
                vec2 t = q - c;
                t = t * t * (3.0 - 2.0 * t);
                return mix(mix(air_hash(c), air_hash(c + vec2(1.0, 0.0)), t.x),
                        mix(air_hash(c + vec2(0.0, 1.0)), air_hash(c + vec2(1.0, 1.0)), t.x), t.y);
            }
            float air_distance(float z) {
                return u_View.w / ((z * 2.0 - 1.0) + u_View.z);
            }

            void main() {
                float alpha = v_Alpha * (1.0 - v_Uv.y * v_Uv.y);
                if (alpha < 0.002) {
                    discard;
                }
                float scene = texelFetch(u_Depth, ivec2(gl_FragCoord.xy), 0).r;
                if (gl_FragCoord.z >= scene) {
                    discard;
                }
                if (scene < 1.0) {
                    // Softly into whatever is behind.
                    float gap = air_distance(scene) - air_distance(gl_FragCoord.z);
                    alpha *= clamp(gap * (v_Kind >= 2 ? 2.5 : 12.0), 0.0, 1.0);
                }
                if (v_Kind >= 2) {
                    // Spindrift: torn into strands that stream along the wisp.
                    vec2 q = vec2(v_Uv.x * 1.6 - v_Age * 4.0, v_Uv.y * 1.7) + v_Seed * vec2(3.7, 1.3);
                    float n = 0.65 * air_noise(q) + 0.35 * air_noise(q * vec2(2.3, 3.1) + 5.0);
                    alpha *= smoothstep(0.25, 0.75, n);
                }
                if (alpha < 0.003) {
                    discard;
                }
                fragColor = vec4(u_Color[v_Kind].rgb, alpha);
            }
            """;
}
