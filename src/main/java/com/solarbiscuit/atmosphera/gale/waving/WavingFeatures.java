package com.solarbiscuit.atmosphera.gale.waving;

import com.solarbiscuit.atmosphera.gale.Gale;
import com.solarbiscuit.atmosphera.gale.GaleConfig;
import com.solarbiscuit.atmosphera.gale.wind.Breeze;
import com.solarbiscuit.atmosphera.gale.wind.ClientOpenness;
import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.feature.Capability;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.mesh.BitField;
import com.solarbiscuit.atmosphera.lib.mesh.BlockMeshHook;
import com.solarbiscuit.atmosphera.lib.mesh.MeshHooks;
import com.solarbiscuit.atmosphera.lib.mesh.VertexBits;
import com.solarbiscuit.atmosphera.lib.options.AtmosOption;
import com.solarbiscuit.atmosphera.lib.shader.ShaderHook;
import com.solarbiscuit.atmosphera.lib.shader.ShaderSnippets;
import com.solarbiscuit.atmosphera.lib.wind.AtmosClock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.GrowingPlantBlock;
import net.minecraft.world.level.block.HorizontalDirectionalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/**
 * The four waving features. Each block gets a 2-bit material {@code wave_class} (1 leaves, 2 plants and hanging,
 * 3 aquatic) and, for the anchored classes, a per-vertex light bit {@code anchor} that pins the vertices on the edge
 * a plant grows from: the bottom for plants and water plants, the top for hanging blocks. Only the first block of a
 * column is anchored (a block above/below of the same class continues the column), so stacked plants bend as one.
 * <p>
 * The vertex snippet moves every other vertex of a classified block by {@code gale_offset(worldPos)}, a pure function
 * of world position and the frame uniforms: vertices shared by neighbouring blocks get the same offset, so nothing
 * cracks. The offset is capped at 0.2 blocks, inside Xenon's section culling margin.
 */
public final class WavingFeatures {
    /** Material wave_class values (shader side); 0 = not waving. */
    private static final int CLASS_LEAVES = 1;
    private static final int CLASS_FLEX = 2;
    private static final int CLASS_AQUATIC = 3;
    /** Wrap of the sway time in gale_Wave.x. Every frequency below is a whole number of cycles per wrap. */
    private static final double SWAY_WRAP = 200.0;
    /** The sway amount and speed sliders read 100% at 30% of 0.1.x's motion (2026-11-02: 70% calmer by default). */
    private static final double AMOUNT_SCALE = 0.3;
    private static final double SPEED_SCALE = 0.3;
    /** Render thread: sway time in seconds x speed, wrapped at SWAY_WRAP. */
    private static double swayTime;

    private static BitField waveClass;
    private static BitField anchor;
    /** 0.2.0: marks hanging blocks inside wave_class 2 (shared with plants), so they get their own response. */
    private static BitField hangingBit;
    /**
     * 0.6.3: hanging vertices that belong to a chain, scaled by the chain sway amount. Block stage: bit 0 = chain
     * above, bit 1 = chain below; vertex stage: 1 when the block is a chain, or the edge it shares is with one, so
     * a chain and the lantern under it agree on their shared vertices.
     */
    private static BitField chainMark;
    /**
     * 0.3.0: per-vertex lever arm of hanging blocks, distance below the chain's anchor in thirds of a block (0-6, 0 =
     * unknown: lever 1). Counted at most two blocks up (inside the slice's margin) and capped at two blocks, so the two
     * blocks sharing a vertex always agree on it, also across a section boundary.
     * <p>
     * 0.12.0: four bits. On plants and water plants the bend weight of {@link BendProfile} (0 = no bend profile), on
     * leaves 0 for a leaf on its tree, 1 for a placed leaf and 2 to 15 for a petal's weight.
     */
    private static BitField lever;
    /**
     * 0.12.0: which half of its block a hanging vertex is on (bit 0 for x, bit 1 for z). With its position that gives the
     * block column it belongs to, also on the edge two columns share, so each strand can swing on its own. 0.13.0: on plants
     * and placed leaves too, which look up the air of their own block (a plant against a wall must not read the other side).
     */
    private static BitField side;
    private static final int LEVER_MAX = 2;

    private WavingFeatures() {
    }

    public static void register() {
        waveClass = VertexBits.material(Gale.MOD_ID, "wave_class", 2);
        anchor = VertexBits.light(Gale.MOD_ID, "anchor", 1);
        hangingBit = VertexBits.light(Gale.MOD_ID, "hanging", 1);
        lever = VertexBits.light(Gale.MOD_ID, "lever", 4);
        chainMark = VertexBits.light(Gale.MOD_ID, "chain", 2);
        side = VertexBits.light(Gale.MOD_ID, "side", 2);
        FrameUniforms.vec4("gale_Chain", "x: chain sway amount (0 = chains hold still), y: placed leaves' share of the sway", out -> {
            out[0] = GaleConfig.chainSway.get().floatValue();
            out[1] = GaleConfig.placedLeaves.get().floatValue();
        });
        FrameUniforms.vec4("gale_Contact", "x: entity bending strength, y: shelter strength, z: chain lever on, w: entities in gale_Push",
                WavingFeatures::writeContact);
        FrameUniforms.vec4("gale_Wave", "x: sway time (s x speed, wraps at 200), y: amplitude, "
                + "z: wind openness at the camera, w: sea level", WavingFeatures::writeWave);
        FrameUniforms.vec4("gale_Lod", "x: sway on Voxy LODs, y: LOD sway distance (blocks), z: canopy shimmer strength",
                WavingFeatures::writeLod);
        FrameUniforms.vec4("gale_Gust", "xy: gust patch scroll, coarse octave, zw: fine octave (blocks, wrapped at 4096)",
                WavingFeatures::writeGust);
        FrameUniforms.vec4("gale_Field", "x: gust patches on, y: wind sheen up close on, z: shockwave strength, "
                + "w: shockwaves in gale_Blast", WavingFeatures::writeField);
        for (int i = 0; i < Shockwaves.MAX; i++) {
            int n = i;
            FrameUniforms.vec4("gale_Blast" + i, "explosion " + i + ": xyz centre relative to the camera, "
                    + "w floor(final radius) * 32 + front radius (0 = none)", out -> Shockwaves.write(n, out));
        }

        FrameUniforms.vec4("gale_PuffBound", "local gusts: xy centre (x, z) of the circle holding them all, relative to the camera, "
                + "z its radius squared (0 = no gust)", Puffs::writeBound);
        for (int i = 0; i < Puffs.MAX; i++) {
            int n = i;
            FrameUniforms.vec4("gale_Puff" + i, "local gust " + i + ": xy centre (x, z) relative to the camera, z 1 / radius "
                    + "squared, w strength (0 = none)", out -> Puffs.write(n, out));
        }

        String cls = waveClass.glslMacro();
        String anc = anchor.glslMacro();
        // n1/n2: cycles per 200 s (0.55 and 1.25 Hz for leaves), amp: blocks at energy 1, lean: steady bend
        // downwind per unit of wind strength, windy: 0 = ignores the wind (water current), 1 = follows it.
        feature("waving_leaves", GaleConfig.leaves, WavingTable.LEAVES, CLASS_LEAVES, false, """
                    if (%1$s(atmos_MaterialBits) == 1u) {
                        // 0.12.0: the leaf code (light bits, so only while the companion feature runs).
                #ifdef ATMOS_F_GALE_WAVING_LEAF_DETAIL
                        uint galeLeafQ = %2$s(atmos_LightBits);
                #else
                        const uint galeLeafQ = 0u;
                #endif
                        if (galeLeafQ >= 2u) {
                            // A flat petal: a slow bob along its along-wind sway, 0 at the flower's center, and a little drift.
                            vec3 galePetal = gale_offsetS(atmos_worldPos(position), 60.0, 140.0, 0.10, 0.0, 1.0, gale_shelterAt(position, 4u, -0.01))
                                    * (float(galeLeafQ - 2u) * (1.0 / 13.0));
                            position += vec3(0.35 * galePetal.x, 0.9 * dot(galePetal.xz, atmos_Wind.xy) + galePetal.y, 0.35 * galePetal.z);
                            gale_SheenScale = 0.5;
                        } else {
                            // A placed leaf keeps the "Placed leaves" share of every motion, and of the sheen with it.
                            float galeKeep = galeLeafQ == 1u ? gale_Chain.y : 1.0;
                            // 0.13.0: the air of its own block; a leaf on its tree has no side bits (they are 0) and takes a
                            // block by position alone, so leaves that share a vertex agree.
                            float galeAir = gale_shelterAt(position, galeLeafQ == 1u ? %3$s(atmos_LightBits) : 4u, -0.01);
                            gale_SheenScale = galeKeep * gale_SheenScale;
                            vec3 galeLeaf = gale_turn(gale_offsetS(atmos_worldPos(position), 110.0, 250.0, 0.08, 0.0, 1.0, galeKeep * galeAir));
                            if (gale_Field.w > 0.5) {
                                // 0.6.0: explosion shockwaves shake leaves too.
                                galeLeaf = gale_cap(galeLeaf + gale_blast(position) * (gale_Field.z * galeKeep));
                            }
                            position += galeLeaf;
                        }
                    }
                """.formatted(cls, lever.glslMacro(), side.glslMacro()));
        // Plants and hanging blocks share wave_class 2 (the anchor bit says which edge is pinned). Whichever of the
        // two features is active emits the code once.
        // 0.2.0: hanging blocks (light bit "hanging") swing as driven damped oscillators: per-term gain and lag
        // (gale_Hang0, gale_Hang1.xy) and a lean and gust that lag and overshoot (gale_Hang1.zw, integrated on the CPU).
        String flex = """
                #ifndef GALE_FLEX
                #define GALE_FLEX
                    if (%1$s(atmos_MaterialBits) == 2u && %2$s(atmos_LightBits) == 0u) {
                        // 0.13.0: a hanging block finds its cell from the top edge up, a plant from the bottom edge down.
                        float galeShelter = gale_shelterAt(position, %6$s(atmos_LightBits), %3$s(atmos_LightBits) != 0u ? 0.01 : -0.01);
                        if (%3$s(atmos_LightBits) != 0u) {
                            // 0.3.0: the lever arm below the chain's anchor (thirds of a block; 0 = unknown, 1 block).
                            float galeQ = float(%4$s(atmos_LightBits));
                            float galeLever = gale_Contact.z > 0.5 && galeQ > 0.5 ? galeQ / 3.0 : 1.0;
                            // 0.10.1: a longer arm swings a little more than in proportion (x1.15 at 2 blocks), and
                            // hanging blocks follow the wind more (amplitude 0.15, lean 0.45; were 0.13, 0.35).
                            float galeArm = galeLever * (1.0 + 0.15 * max(galeLever - 1.0, 0.0));
                            // 0.6.3: chains sway by the chain sway amount (0 = they hold still); 0.10.1: applied before
                            // the 0.2-block cap, so a chain sway above 100%% never exceeds it.
                            float galeChainScale = %5$s(atmos_LightBits) != 0u ? gale_Chain.x : 1.0;
                            // 0.12.0: every strand (a block column) swings in its own time: four random numbers from its
                            // column shift the phases, change the speeds (whole cycles per 200 s, so the wrap stays
                            // seamless), mix the two lean oscillators and shorten the reach. The blocks of one strand share
                            // the column and stay joined. Neighbors were 26 degrees apart before and leaned as one.
                            vec3 galeHangP = atmos_worldPos(position);
                            vec4 galeOwn = gale_strand(galeHangP.xz, %6$s(atmos_LightBits));
                            vec4 galeOwnR0 = gale_Hang0 + vec4(0.0, 6.2831853 * galeOwn.x, 0.0, 6.2831853 * galeOwn.y);
                            vec4 galeOwnR1 = vec4(gale_Hang1.x * (0.8 + 0.8 * galeOwn.w), gale_Hang1.y + 6.2831853 * galeOwn.z,
                                    mix(gale_Hang1.zw, gale_Hang2.xy, galeOwn.w) * (0.85 + 0.3 * galeOwn.x));
                            vec3 galeHangOff = gale_offsetRS(galeHangP, 82.0 + floor(galeOwn.z * 16.99), 190.0 + floor(galeOwn.w * 40.99),
                                    0.15, 0.45, 1.0, galeOwnR0, galeOwnR1, galeShelter * galeArm * galeChainScale);
                            // After the cap, so that strands at it in a storm do not move as one again.
                            galeHangOff = gale_turn(galeHangOff) * (0.75 + 0.25 * galeOwn.y);
                            if (galeQ > 0.5) {
                                // 0.6.0 arc: a swinging pendulum rises at the ends of its swing.
                                galeHangOff = gale_arc(galeHangOff, 1.0 / max(galeLever, 0.3333));
                            }
                            position += galeHangOff;
                        } else if (%5$s(atmos_LightBits) != 0u) {
                            // 0.11.0: big dripleaf on a tall stem: 15%% of a plant's sway, slower, over 3 blocks of stem.
                            position += gale_turn(gale_offsetS(atmos_worldPos(position), 60.0, 140.0, 0.02, 0.45, 1.0, galeShelter))
                                    * gale_bendWeight(%4$s(atmos_LightBits));
                        } else {
                            vec3 galeOff = gale_turn(gale_offsetS(atmos_worldPos(position), 90.0, 210.0, 0.13, 0.45, 1.0, galeShelter));
                            vec3 galeExtra = vec3(0.0);
                            if (gale_Contact.x > 0.0 && gale_Contact.w > 0.5) {
                                galeExtra += gale_push(position) * gale_Contact.x;
                            }
                            if (gale_Field.w > 0.5) {
                                galeExtra += gale_blast(position) * gale_Field.z;
                            }
                            galeOff = gale_cap(galeOff + galeExtra);
                            // 0.6.0 bend profile: tall plants curve from the root; 0.12.0: the weight comes with the vertex.
                            uint galeBendQ = %4$s(atmos_LightBits);
                            if (galeBendQ != 0u) {
                                galeOff = gale_arc(galeOff * gale_bendWeight(galeBendQ), -1.0);
                            }
                            position += galeOff;
                        }
                    }
                #endif
                """.formatted(cls, anc, hangingBit.glslMacro(), lever.glslMacro(), chainMark.glslMacro(), side.glslMacro());
        feature("waving_plants", GaleConfig.plants, WavingTable.PLANTS, CLASS_FLEX, true, flex);
        feature("waving_hanging", GaleConfig.hanging, WavingTable.HANGING, CLASS_FLEX, true, flex);
        feature("waving_aquatic", GaleConfig.aquatic, WavingTable.AQUATIC, CLASS_AQUATIC, true, """
                    if (%s(atmos_MaterialBits) == 3u && %s(atmos_LightBits) == 0u) {
                        vec3 galeWater = gale_offset(atmos_worldPos(position), 40.0, 100.0, 0.11, 0.0, 0.15);
                        uint galeWaterQ = %s(atmos_LightBits);
                        if (galeWaterQ != 0u) {
                            galeWater = gale_arc(galeWater * gale_bendWeight(galeWaterQ), -1.0);
                        }
                        position += galeWater;
                    }
                """.formatted(cls, anc, lever.glslMacro()));
        FrameUniforms.vec4(features[2], "gale_Hang0", "hanging response: x, y: gain and lag (rad) of the n1 term, z, w: of the n2 term",
                WavingFeatures::writeHang0);
        FrameUniforms.vec4(features[2], "gale_Hang1", "hanging response: x, y: gain and lag of the n1+n2 term, z: lean drive, w: gust drive (oscillator outputs)",
                WavingFeatures::writeHang1);
        FrameUniforms.vec4(features[2], "gale_Hang2", "hanging response, a second and slower swing: x: lean drive, y: gust drive",
                WavingFeatures::writeHang2);
        // 0.12.0: the leaf code needs light bits, which plain waving leaves must not (they also run without Xenon's compact
        // vertex format), so it has a feature of its own. The petals' material bits come from it too: without their
        // weights they would slide about as whole blocks.
        AtmosFeature leafDetail = AtmosFeature.builder(Gale.MOD_ID, "waving_leaf_detail")
                .provides(Capability.WAVING_FOLIAGE)
                .switchedBy(GaleConfig.waving)
                .enabledWhen(() -> GaleConfig.waving.enabled().get() && GaleConfig.leaves.get())
                .uses(AtmosFeature.Uses.TERRAIN_SHADER, AtmosFeature.Uses.MESH_BITS, AtmosFeature.Uses.LIGHT_BITS)
                .register();
        MeshHooks.registerBlock(leafDetail, new WaveHook(WavingTable.LEAVES, waveClass.set(0, CLASS_LEAVES), false, true));
        for (int i = 0; i < EntityPush.MAX; i++) {
            int n = i;
            FrameUniforms.vec4(features[1], "gale_Push" + i, "entity " + i + " pushing plants aside: xyz feet relative to the camera, w radius (0 = none)",
                    out -> EntityPush.write(n, out));
        }
        com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader.requireInTerrain(features[0]);
        com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader.requireInTerrain(features[1]);
        com.solarbiscuit.atmosphera.lib.world.ColumnFieldShader.requireInTerrain(features[2]);
        FrameUniforms.vec4(features[0], "gale_Flutter", "x: leaf flutter strength (brightness, 0 = off), y: fade start, z: fade end (blocks)",
                WavingFeatures::writeFlutter);
        // Leaf flutter (0.2.0): leaves near the camera brighten and darken a little per half-block cell, as leaves
        // turning in the light. 4.5 and 6.55 cycles per sway second (whole cycles per 200 s), under 10 Hz at any speed.
        ShaderSnippets.register(features[0], ShaderHook.FRAG_PRE_FOG, ShaderSnippets.PASS_ALL, 0, """
                    // 0.10.6: leaves past the fade end (where the fade is exactly 0) stop at one dot product.
                    if (%1$s(v_AtmosMaterialBits) == 1u && gale_Flutter.x > 0.0
                            && dot(v_AtmosRelPos, v_AtmosRelPos) < gale_Flutter.z * gale_Flutter.z) {
                #ifdef ATMOS_F_GALE_WAVING_LEAF_DETAIL
                        // 0.12.0: a placed leaf flutters as little as it moves, a petal not at all.
                        uint galeLeafQ = %2$s(v_AtmosLightBits);
                        float galeKeep = galeLeafQ == 0u ? 1.0 : galeLeafQ == 1u ? gale_Chain.y : 0.0;
                #else
                        const float galeKeep = 1.0;
                #endif
                        float galeFd = length(v_AtmosRelPos);
                        // 0.11.0: without the pixel-size term, which is 1 over the whole fade range on any window taller
                        // than 270 pixels.
                        float galeFade = 1.0 - smoothstep(gale_Flutter.y, gale_Flutter.z, galeFd);
                        if (galeFade > 0.0) {
                            // 0.11.0: wrapped at 8192 half blocks (the 4096-block wrap of atmos_CameraPos), so the pattern
                            // stays put when the camera crosses a wrap.
                            uvec3 galeQ = uvec3(ivec3(floor((v_AtmosRelPos + atmos_CameraPos.xyz) * 2.0)) & 8191);
                            uint galeHash = (galeQ.x * 73856093u) ^ (galeQ.y * 19349663u) ^ (galeQ.z * 83492791u);
                            galeHash = (galeHash ^ (galeHash >> 13u)) * 1274126177u;
                            float galeH = float(galeHash & 65535u) * (1.0 / 65535.0);
                            float galeC = gale_Wave.x * 0.0314159265;
                            float galeF = 0.6 * sin(galeC * 900.0 + galeH * 6.2831853) + 0.4 * sin(galeC * 1310.0 + galeH * 17.0);
                            diffuseColor.rgb *= 1.0 + gale_Flutter.x * galeKeep * galeFade * galeF;
                        }
                    }
                """.formatted(cls, lever.glslMacro()));

        // Voxy LOD terrain (AtmospheraLib compat.voxy): the same gale_offset, then a canopy shading wave further out
        lod(features[0], cls, 1, "110.0, 250.0, 0.08, 0.0, 1.0", 0.08, false);
        lod(features[1], cls, 2, "90.0, 210.0, 0.13, 0.45, 1.0", 0.13, true);
        lod(features[2], cls, 2, "90.0, 210.0, 0.13, 0.45, 1.0", 0.13, true);
        lod(features[3], cls, 3, "40.0, 100.0, 0.11, 0.0, 0.15", 0.11, true);
        // The LOD refresh rate follows in writeLod: the settings are not loaded yet here, and a development run throws.
    }

    /**
     * Sway on Voxy LODs, in three zones by camera distance d (see GALE-REPORT.md):
     * <ul>
     *   <li>d up to the end of the vanilla-to-LOD transition: exactly the vertex offset vanilla blocks get, so the
     *       dithered transition shows no seam; 0.6.2: this full weight eases out over the next half transition width,
     *       since vanilla chunks (loaded by horizontal chunk distance) can reach past the transition's 3D end;</li>
     *   <li>further out: the offset fades with its size on screen (gone once the motion would be under ~0.35 px, where
     *       it only shimmers), and a low-frequency shading wave from Gale's own wind terms takes over;</li>
     *   <li>the last 20% of the LOD sway distance: both fade out.</li>
     * </ul>
     * Offsets only move quads Voxy keeps one voxel wide (LOD 0 foliage, leaf cards), so merged quads never crack; on
     * merged plant strips only the top edge moves. The shading wave is evaluated per fragment, so coarse merged quads
     * do not alias.
     */
    private static void lod(AtmosFeature feature, String cls, int classValue, String params, double amplitude, boolean anchored) {
        if (feature == null) {
            return;
        }
        ShaderSnippets.register(feature, ShaderHook.LOD_DECL, ShaderSnippets.PASS_ALL, 0, WAVE_DECL + DECL + LOD_DECL);
        String pinned = anchored
                ? "((v.quadFlags & VOXY_EXT_QUAD_UNMERGED) != 0u"
                        + " ? ((voxyExt_anchor(v.quadFlags) == 1u && v.voxelFracY < 0.1) || (voxyExt_anchor(v.quadFlags) == 2u && v.voxelFracY > 0.9))"
                        + " : v.voxelFracY < 0.1)"
                : "false";
        String merged = anchored ? "" : "                if ((v.quadFlags & VOXY_EXT_QUAD_UNMERGED) == 0u) galeGeo = 0.0;\n";
        // Plants and hanging blocks share class 2: whichever of the two is active emits it once (like GALE_FLEX)
        ShaderSnippets.register(feature, ShaderHook.LOD_VERTEX, ShaderSnippets.PASS_ALL, 0, """
                #ifndef GALE_LOD_CLASS_%2$d
                #define GALE_LOD_CLASS_%2$d
                    if (%1$s(atmos_MaterialBits) == %2$du && gale_Lod.x > 0.5) {
                        float galeD = length(position);
                        float galeZone = gale_lodZone(galeD);
                        if (galeZone > 0.0) {
                            float galeGeo = galeZone * gale_lodPixelWeight(galeD, v.blocksPerPixel, %5$s * gale_Wave.y);
                %4$s                if (galeGeo > 0.0 && !%3$s) {
                                position += gale_offset(atmos_worldPos(position), %6$s) * galeGeo;
                            }
                            // 0.5.0: with the sheen up close, LODs carry it at full weight too (no seam at the
                            // transition); without it, it ramps in where the motion fades (0.1.5 rule).
                            float galeRamp = gale_Field.y > 0.5 ? 1.0
                                    : (1.0 - galeGeo) * smoothstep(atmos_Lod.y, 1.5 * atmos_Lod.y, galeD);
                            v.vary.x = max(v.vary.x, galeZone * galeRamp);
                        }
                    }
                #endif
                """.formatted(cls, classValue, pinned, merged, glslFloat(amplitude * 1.5), params));
        ShaderSnippets.register(feature, ShaderHook.LOD_FRAGMENT, ShaderSnippets.PASS_SOLID | ShaderSnippets.PASS_CUTOUT, 0, """
                #ifndef GALE_LOD_SHIMMER
                #define GALE_LOD_SHIMMER
                    if (%s(atmos_MaterialBits) != 0u && f.vary.x > 0.001 && gale_Lod.z > 0.0) {
                        f.colour.rgb *= 1.0 + gale_Lod.z * gale_canopyWave(atmos_worldPos(f.relPos)) * f.vary.x;
                    }
                #endif
                """.formatted(cls));
    }

    private static String glslFloat(double value) {
        return String.format(java.util.Locale.ROOT, "%.4f", value);
    }

    private static void feature(String name, AtmosOption<Boolean> toggle, byte kind, int classValue, boolean anchored,
                                String code) {
        AtmosFeature registered = featureImpl(name, toggle, kind, classValue, anchored, code);
        features[featureCount++] = registered;
    }

    private static final AtmosFeature[] features = new AtmosFeature[4];
    private static int featureCount;

    private static AtmosFeature featureImpl(String name, AtmosOption<Boolean> toggle, byte kind, int classValue, boolean anchored,
                                String code) {
        AtmosFeature.Builder builder = AtmosFeature.builder(Gale.MOD_ID, name)
                .provides(Capability.WAVING_FOLIAGE)
                .switchedBy(GaleConfig.waving)
                .enabledWhen(() -> GaleConfig.waving.enabled().get() && toggle.get());
        AtmosFeature feature = anchored
                ? builder.uses(AtmosFeature.Uses.TERRAIN_SHADER, AtmosFeature.Uses.MESH_BITS, AtmosFeature.Uses.LIGHT_BITS).register()
                : builder.uses(AtmosFeature.Uses.TERRAIN_SHADER, AtmosFeature.Uses.MESH_BITS).register();
        MeshHooks.registerBlock(feature, anchored ? anchoredHook(kind, classValue) : swayHook(kind, classValue));
        ShaderSnippets.register(feature, ShaderHook.VERT_DECL, ShaderSnippets.PASS_ALL, 0, WAVE_DECL + DECL);
        ShaderSnippets.register(feature, ShaderHook.VERT_POSITION, ShaderSnippets.PASS_ALL, 0, code);
        // 0.5.0 wind sheen up close: foliage brightens and darkens with the passing gust wave, the same function and
        // strength as the LOD canopy shimmer, so near and far meet without a seam. Hanging blocks (lanterns) are left
        // out. Guarded: emitted once whichever features are active.
        // 0.6.1: per vertex, scaling v_Color (the fragment multiplies the texture by it, so the result is the same
        // product), instead of per foliage fragment: measured +0.075 ms on Xenon's terrain pass at 1440p with the
        // 0.5.0-0.6.0 options on, most of it the per-fragment gust noise. The wave's shortest wavelength is about 14
        // blocks, so interpolating it across 1-block quads changes the brightness by under 0.1%. LODs keep it per
        // fragment (merged quads are coarse); same function, so the transition stays seamless.
        ShaderSnippets.register(feature, ShaderHook.VERT_POST_LIGHT, ShaderSnippets.PASS_ALL, 0, """
                #ifndef GALE_SHEEN
                #define GALE_SHEEN
                    if (gale_Field.y > 0.5 && gale_Lod.z > 0.0 && %1$s(atmos_MaterialBits) != 0u
                            && %2$s(atmos_LightBits) == 0u) {
                        v_Color.rgb *= 1.0 + gale_Lod.z * gale_SheenScale * gale_canopyWave(atmos_worldPos(position));
                    }
                #endif
                """.formatted(waveClass.glslMacro(), hangingBit.glslMacro()));
        return feature;
    }

    /**
     * Leaves sway as a whole block; plants, hanging and aquatic blocks pin the growing edge of a column's first block.
     * One class for all four features, so the lib's per-block hook call stays bimorphic (Gale and Torrente) and the
     * JIT can inline it.
     */
    private static WaveHook swayHook(byte kind, int classValue) {
        return new WaveHook(kind, waveClass.set(0, classValue), false, false);
    }

    /**
     * 0.6.3: a hanging chain block. 0.7.3: asked of the table, which flags vertical ChainBlocks and the blocks of the
     * {@code chains} JSON key (Supplementaries rope), and clears the flag for anything a JSON or the blacklist stops.
     */
    private static boolean isChain(BlockState state) {
        return WavingTable.isChain(state);
    }

    /** 0.11.0: heavy plants move only in columns of at least this many blocks: three stems and the leaf. */
    private static final int HEAVY_MIN = 4;

    /**
     * 0.11.0: how many heavy blocks are under this one (0..3, capped), or -1 when its whole column is shorter than
     * {@link #HEAVY_MIN}. Every block of a column gets the same answer, so the joints between them never open.
     */
    private static int heavyHeight(BlockAndTintGetter level, BlockPos pos) {
        int below = 0;
        while (below < HEAVY_MIN - 1 && heavyAt(level, pos, -below - 1)) {
            below++;
        }
        int total = below + 1;
        for (int up = 1; total < HEAVY_MIN; up++, total++) {
            if (!heavyAt(level, pos, up)) {
                return -1;
            }
        }
        return below;
    }

    private static boolean heavyAt(BlockAndTintGetter level, BlockPos pos, int dy) {
        int local = (pos.getY() & 15) + dy;
        if (local >= -2 && local <= 17) {
            return WavingTable.isHeavy(MeshHooks.blockAt(level, pos.getX(), pos.getY() + dy, pos.getZ()));
        }
        // Three blocks away across a section border is outside the mesher's slice (2 blocks). 0.11.4 (deep-dive
        // GALE-001): counted as not heavy. Until 0.11.3 this asked the live ClientLevel from a mesh worker, which can
        // read a chunk while the main thread unloads it. Only the lowest and highest block of a section get here, and
        // only for a dripleaf whose column crosses the border: it may stay still where it used to sway.
        return false;
    }

    private static WaveHook anchoredHook(byte kind, int classValue) {
        return new WaveHook(kind, waveClass.set(0, classValue), true, false);
    }

    /** 0.12.0: a column that grows to any length counts two blocks for its bend, as all did before. */
    private static boolean growing(BlockState state) {
        return WavingTable.kind(state) == WavingTable.AQUATIC || state.getBlock() instanceof GrowingPlantBlock;
    }

    /** 0.12.0: blocks of the same class directly {@code step} (+1 up, -1 down) of this one, at most {@code max}. */
    private static int run(BlockAndTintGetter level, BlockPos pos, int step, int max, byte kind) {
        int n = 0;
        while (n < max && WavingTable.kindAt(level, pos, step * (n + 1)) == kind) {
            n++;
        }
        return n;
    }

    /**
     * 0.12.0: a petal's code for one vertex. A huge clover is four petals round a corner; as Biomes O' Plenty places them,
     * north is the flower's northwest quarter (its center at the block's southeast corner), and so on round.
     */
    private static int petalCode(BlockState state, float x, float y, float z) {
        Direction facing = state.hasProperty(HorizontalDirectionalBlock.FACING)
                ? state.getValue(HorizontalDirectionalBlock.FACING) : Direction.NORTH;
        int centerX = facing == Direction.NORTH || facing == Direction.WEST ? 1 : 0;
        int centerZ = facing == Direction.NORTH || facing == Direction.EAST ? 1 : 0;
        return BendProfile.petalCode(x, y, z, centerX, centerZ);
    }

    private static final class WaveHook implements BlockMeshHook {
        private final byte kind;
        private final int material;
        private final boolean anchored;
        private final int pinned;
        private final boolean top;
        private final int towardsRoot;
        /** Hanging kind: the block-wide "hanging" light bit (0.2.0). */
        private final int hang;
        /** 0.12.0: the leaf codes and the petals, and nothing else ("waving_leaf_detail"). */
        private final boolean leafDetail;
        /** 0.13.0: every vertex says which half of the block it is on. */
        private final boolean sided;

        WaveHook(byte kind, int material, boolean anchored, boolean leafDetail) {
            this.kind = kind;
            this.material = material;
            this.anchored = anchored;
            this.leafDetail = leafDetail;
            this.pinned = anchored ? anchor.set(0, 1) : 0;
            this.top = kind == WavingTable.HANGING;
            this.towardsRoot = top ? 1 : -1;
            this.hang = top ? hangingBit.set(0, 1) : 0;
            this.sided = top || kind == WavingTable.PLANTS;
        }

        @Override
        public int materialBits(BlockState state, BlockPos pos, BlockAndTintGetter level) {
            if (WavingTable.kind(state) != kind) {
                return 0;
            }
            if (!anchored) {
                // 0.12.0: petals belong to the leaf detail hook, all other leaves to the plain one.
                return WavingTable.isPetal(state) == leafDetail ? material : 0;
            }
            // 0.11.0: a dripleaf on a short stem stays still.
            return WavingTable.isHeavy(state) && heavyHeight(level, pos) < 0 ? 0 : material;
        }

        @Override
        public int lightBits(BlockState state, BlockPos pos, BlockAndTintGetter level) {
            if (WavingTable.kind(state) != kind) {
                return 0;
            }
            if (!anchored) {
                return leafDetail && WavingTable.isPlaced(state) ? lever.set(0, BendProfile.LEAF_PLACED) : 0;
            }
            if (WavingTable.isHeavy(state)) {
                // 0.11.0: marked by the chain bit without the hanging bit; the lever holds blocks above the root + 1.
                int height = heavyHeight(level, pos);
                return height < 0 ? pinned : lever.set(chainMark.set(0, 1), height + 1);
            }
            // Inside a column (same class towards the root): this block's root edge moves like the block it
            // touches, so leave it free.
            boolean continues = WavingTable.kindAt(level, pos, towardsRoot) == kind;
            int bits = (continues ? 0 : pinned) | hang;
            if (top) {
                // 0.6.3: chain neighbours (one block up and down, inside the slice margin), for the chain mark.
                int near = 0;
                if (isChain(MeshHooks.blockAt(level, pos.getX(), pos.getY() + 1, pos.getZ()))) {
                    near |= 1;
                }
                if (isChain(MeshHooks.blockAt(level, pos.getX(), pos.getY() - 1, pos.getZ()))) {
                    near |= 2;
                }
                bits = chainMark.set(bits, near);
            }
            if (top && GaleConfig.chainSwing.get()) {
                // 0.3.0: blocks of the chain above this one, at most LEVER_MAX (block-level here; per vertex below).
                int depth = !continues ? 0 : WavingTable.kindAt(level, pos, 2) == kind ? 2 : 1;
                bits = lever.set(bits, depth + 1);
            } else if (!top && (GaleConfig.plantBend.get() || WavingTable.isStiff(state))) {
                // 0.6.0 bend profile, block code (per vertex below); 0.12.0: over three blocks, see BendProfile.
                int localY = pos.getY() & 15;
                int below = continues ? run(level, pos, -1, BendProfile.reachDown(localY), kind) : 0;
                int above = run(level, pos, 1, 2, kind);
                bits = lever.set(bits, BendProfile.blockCode(below, above, localY, growing(state)));
            }
            return bits;
        }

        @Override
        public boolean perVertex(BlockState state) {
            return anchored ? WavingTable.kind(state) == kind
                    : leafDetail && (WavingTable.isPetal(state) || WavingTable.isPlaced(state));
        }

        @Override
        public int lodMaterialBits(BlockState state) {
            // 0.11.0: LODs cannot count a stem, so heavy plants stay still there (their sway is 0.02 blocks).
            // 0.12.0: nor petals, which would slide about whole. 0.13.1: nor stiff stalks, which sway as little as heavy plants.
            return WavingTable.kind(state) == kind && !leafDetail && !WavingTable.isHeavy(state) && !WavingTable.isStiff(state)
                    && !WavingTable.isPetal(state) ? material : 0;
        }

        /** LOD 0 quads stay one voxel wide (per-vertex sway); plants pin the bottom of a column, hanging blocks the top. */
        @Override
        public int lodShape(BlockState state) {
            if (WavingTable.kind(state) != kind || leafDetail || WavingTable.isPetal(state)) {
                return 0;
            }
            int pin = !anchored ? 0 : (top ? BlockMeshHook.LOD_ANCHOR_TOP : BlockMeshHook.LOD_ANCHOR_BOTTOM);
            return BlockMeshHook.LOD_UNMERGED | pin;
        }

        @Override
        public int vertexLightBits(BlockState state, int bits, float x, float y, float z) {
            if (!anchored) {
                return WavingTable.isPetal(state) ? lever.set(bits, petalCode(state, x, y, z))
                        : side.set(bits, (x >= 0.5f ? 1 : 0) | (z >= 0.5f ? 2 : 0));
            }
            if (sided) {
                bits = side.set(bits, (x >= 0.5f ? 1 : 0) | (z >= 0.5f ? 2 : 0));
            }
            int stored = lever.get(bits);
            if (!top && chainMark.get(bits) != 0) {
                // 0.11.0: height above the root, capped at 3 blocks; 0.12.0: stored as its weight.
                float h = stored - 1 + Math.max(0f, Math.min(1f, y));
                return lever.set(bits, BendProfile.store(BendProfile.heavyWeight(h)));
            }
            if (stored > 0 && !top) {
                // The top edge of one block and the bottom edge of the block above give the same weight (BendProfile).
                bits = lever.set(bits, BendProfile.store(WavingTable.isStiff(state) ? BendProfile.stiffWeight(stored, y)
                        : growing(state) ? BendProfile.growingWeight(stored, y) : BendProfile.weight(stored, y)));
            } else if (stored > 0) {
                // 0.3.0: lever = blocks above (0-2) + this vertex's drop below the block top, capped at 2 blocks, in
                // thirds. The top edge of one block and the bottom edge of the block above give the same value.
                float arm = Math.min(LEVER_MAX, (stored - 1) + (1f - Math.max(0f, Math.min(1f, y))));
                // At least a third: 0 means "unknown" to the shader (lever 1), and only the pinned top edge has arm 0.
                bits = lever.set(bits, Math.max(1, Math.round(arm * 3f)));
            }
            if (top) {
                // 0.6.3: the chain mark per vertex. A vertex on an edge shared with a chain is marked from both
                // blocks, so a chain and the lantern below it scale their shared vertices alike (no crack).
                int near = chainMark.get(bits);
                boolean mark = isChain(state) || (y > 0.9f && (near & 1) != 0) || (y < 0.1f && (near & 2) != 0);
                bits = chainMark.set(bits, mark ? 1 : 0);
            }
            if (anchor.get(bits) == 0) {
                return bits;
            }
            boolean rootEdge = top ? y > 0.9f : y < 0.1f;
            return rootEdge ? bits : anchor.set(bits, 0);
        }
    }

    /**
     * Render thread, once per rendered frame (RenderTickEvent, after the lib has stepped AtmosClock): advances the sway
     * time from the smoothed world clock. Raw game time raced while an integrated server caught up (with Better Days
     * it is resent every tick); integrating here, not in the uniform writer, keeps the step once per frame however
     * often the uniform block is rewritten, and a speed change does not jump the phase.
     */
    /** 0.7.0: Gale's sway time (seconds x speed x storm tempo, wraps at 200), for banners and ropes. Render thread. */
    public static double swayTime() {
        return swayTime;
    }

    public static void stepSwayTime() {
        double dt = AtmosClock.deltaSeconds();
        stepTempo(dt);
        swayTime = (swayTime + dt * GaleConfig.speed.get() * SPEED_SCALE * tempo) % SWAY_WRAP;
        stepGust(dt);
        stepContact();
        double held = AtmosClock.overrideSeconds();
        if (!Double.isNaN(held)) {
            // Lib dev clock override (lib 0.6.1): a held sway time, for frame-exact test shots.
            swayTime = held % SWAY_WRAP;
        }
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level != null) {
            // 0.10.6: the camera openness is updated here, once per frame, before the rain tilt reads it; it was
            // updated by the uniform writer later in the frame, so the tilt used the previous frame's value.
            Vec3 eye = mc.gameRenderer.getMainCamera().getPosition();
            cameraOpenness = ClientOpenness.update(level, eye.x, eye.y, eye.z);
            stepDrive(level);
            // 0.4.0: rain and snow lean with the same smoothed drive the lanterns follow.
            com.solarbiscuit.atmosphera.gale.weather.RainTilt.step(DRIVE_WIND.dirX, DRIVE_WIND.dirZ,
                    driveStarted ? leanX : DRIVE_WIND.strength, driveStarted ? gustX : DRIVE_WIND.gust, cameraOpenness);
            // 0.11.0 "Visible wind": the breeze at the camera and the local gusts it sends over the foliage.
            Breeze.step(level, leanX, cameraOpenness, mc.getFrameTime());
            boolean gusts = GaleConfig.localGusts.get() && GaleConfig.waving.enabled().get() && GaleConfig.moduleOn();
            Puffs.step(level, eye, Math.min(dt, 0.25), gusts ? GaleConfig.localGustStrength.get() : 0.0, Breeze.level(),
                    leanX, DRIVE_WIND.dirX, DRIVE_WIND.dirZ);
        } else {
            driveStarted = false;
            tempo = 1.0; // 0.14.4 (GALE-021): the next world does not start at the last one's storm tempo
            cameraOpenness = 1f;
            Breeze.clear();
            Puffs.clear();
        }
    }

    /** Render thread, when the uniform block is written (also while the features are off, so it stays cheap). */
    private static void writeWave(float[] out) {
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        // 0.11.0: foliage sways up to 25% further in breezy weather, with the local gusts.
        double breezy = GaleConfig.localGusts.get() ? 1.0 + 0.25 * GaleConfig.localGustStrength.get() * Breeze.level() : 1.0;
        out[1] = (float) (GaleConfig.amplitude.get() * AMOUNT_SCALE * breezy);
        if (level == null) {
            out[0] = 0f;
            out[2] = 1f;
            out[3] = 63f;
            return;
        }
        out[0] = (float) swayTime;
        out[2] = cameraOpenness;
        out[3] = level.getSeaLevel();
    }

    /** The eased biome openness at the camera, updated once per frame in {@link #stepSwayTime} (0.10.6). */
    private static float cameraOpenness = 1f;

    // ---- Field (0.5.0): storm tempo and gust patches ----
    /** The sway runs this much faster in strong wind (1 in calm weather). */
    private static double tempo = 1.0;
    private static double appliedTempo = 1.0;
    /** Above it, leaf flutter could pass 10 Hz at the top sway speed (6.55 cycles per sway second x 0.6 x 1.6). */
    private static final double MAX_TEMPO = 1.6;
    /** Calm-weather wind strength: no speed-up below it. */
    private static final double CALM_STRENGTH = 0.22;
    /** Time constant (s) the tempo eases with (0.6.1). */
    private static final double TEMPO_EASE = 0.5;
    /** The gust lattice repeats every 4096 blocks (the atmos_worldPos wrap); the scroll wraps with it. */
    private static final double GUST_WRAP = 4096.0;
    private static double gustX1, gustZ1, gustX2, gustZ2;

    /**
     * Storm tempo: the sway time advances at {@code 1 + 0.6 (lean - calm)}, capped at 1.6, from the lean oscillator of
     * the previous frame (smooth, so a gust never jumps the phase: the time is integrated). The hanging response is
     * recomputed for it, so a lantern's own swing frequency stays fixed in real time.
     */
    private static void stepTempo(double dt) {
        double target = 1.0;
        if (GaleConfig.stormTempo.get() && driveStarted) {
            target = Math.min(MAX_TEMPO, 1.0 + 0.6 * Math.max(0.0, leanX - CALM_STRENGTH));
        }
        // 0.6.1: eased over TEMPO_EASE seconds. The lean is already smooth, but switching the option (or rejoining)
        // stepped the tempo, and with it the hanging lag (up to about 55 degrees between tempo 1 and 1.6): a lantern
        // jumped. A held clock (the lib's override) snaps, so frame-exact shots are unchanged. 0.11.0: a paused game also
        // has dt 0 and used to snap too, so lanterns jumped when the menu opened; it now holds.
        if (dt > 0.0) {
            tempo += (target - tempo) * (1.0 - Math.exp(-Math.min(dt, 0.25) / TEMPO_EASE));
        } else if (!Double.isNaN(AtmosClock.overrideSeconds())) {
            tempo = target;
        }
        if (Math.abs(tempo - appliedTempo) > 1e-3) {
            appliedTempo = tempo;
            hangGains(tempo, HANG);
        }
    }

    /**
     * Gust patches drift downwind at {@code 3 + 6 lean} blocks per second (times the sway speed slider), the fine
     * octave 1.6 times as fast and a little across the wind. Integrated, so a turning wind bends the path instead of
     * racing the pattern; held by the lib's clock override (zero step), so test shots stay frame-exact.
     */
    private static void stepGust(double dt) {
        if (dt <= 0.0) {
            return;
        }
        double rate = dt * GaleConfig.speed.get() * (3.0 + 6.0 * Math.max(0.0, driveStarted ? leanX : DRIVE_WIND.strength));
        double dx = DRIVE_WIND.dirX;
        double dz = DRIVE_WIND.dirZ;
        gustX1 = wrapGust(gustX1 + dx * rate);
        gustZ1 = wrapGust(gustZ1 + dz * rate);
        gustX2 = wrapGust(gustX2 + (1.6 * dx - 0.35 * dz) * rate);
        gustZ2 = wrapGust(gustZ2 + (1.6 * dz + 0.35 * dx) * rate);
    }

    private static double wrapGust(double v) {
        v %= GUST_WRAP;
        return v < 0.0 ? v + GUST_WRAP : v;
    }

    private static void writeGust(float[] out) {
        out[0] = (float) gustX1;
        out[1] = (float) gustZ1;
        out[2] = (float) gustX2;
        out[3] = (float) gustZ2;
    }

    private static void writeField(float[] out) {
        out[0] = GaleConfig.gustPatches.get() ? 1f : 0f;
        out[1] = GaleConfig.windSheen.get() ? 1f : 0f;
        out[2] = GaleConfig.entityBending.get().floatValue();
        out[3] = Shockwaves.count;
    }

    // ---- Hanging response (0.2.0) ----
    /** Natural frequency of the hanging swing in cycles per 200 s of sway time (between n1 = 90 and n2 = 210). */
    private static final double HANG_N0 = 150.0;
    private static final double HANG_ZETA = 0.25;
    /** Lean and gust oscillator, real time: 0.35 Hz, lightly damped, so a gust makes lanterns overshoot and settle. */
    private static final double DRIVE_OMEGA = 2.2;
    private static final double DRIVE_ZETA = 0.18;
    /**
     * Render thread: the hanging response for the current storm tempo. 0.10.5: rewritten in place (the stepper and the
     * uniform writers are all on the render thread); a new array and three scratch arrays per frame while the tempo
     * eased added up in long storms.
     */
    private static final float[] HANG = hangGains(1.0, new float[6]);
    private static final com.solarbiscuit.atmosphera.lib.wind.WindVector DRIVE_WIND = new com.solarbiscuit.atmosphera.lib.wind.WindVector();
    private static double leanX, leanV, gustX, gustV;
    /** 0.12.0: a second, slower oscillator (0.24 Hz), so strands that mix the two overshoot and settle at different times. */
    private static final double DRIVE2_OMEGA = 1.5;
    private static double lean2X, lean2V, gust2X, gust2V;
    private static boolean driveStarted;

    /**
     * Steady-state response of a damped oscillator x'' + 2 zeta w0 x' + w0^2 x = w0^2 u to each sine of the sway:
     * gain 1 / sqrt((1 - r^2)^2 + (2 zeta r)^2) and lag atan2(2 zeta r, 1 - r^2), r = n / n0. Gains are scaled so the
     * main pair (weights 0.65, 0.35) keeps its total, so the response reshapes the motion instead of growing it.
     * 0.5.0: {@code tempo} is the storm tempo; the drive frequencies speed up with it in real time while the natural
     * frequency does not, so r = n * tempo / n0.
     */
    static float[] hangGains(double tempo, float[] out) {
        // out: gain and lag for n = 90, 210 and 300; the gains are normalised once the first two are known.
        double g0 = 0.0;
        double g1 = 0.0;
        for (int i = 0; i < 3; i++) {
            double n = i == 0 ? 90.0 : i == 1 ? 210.0 : 300.0;
            double r = n * tempo / HANG_N0;
            double a = 1.0 - r * r;
            double b = 2.0 * HANG_ZETA * r;
            double g = 1.0 / Math.sqrt(a * a + b * b);
            if (i == 0) {
                g0 = g;
            } else if (i == 1) {
                g1 = g;
            }
            out[2 * i] = (float) g;
            out[2 * i + 1] = (float) Math.atan2(b, a);
        }
        double k = 1.0 / (0.65 * g0 + 0.35 * g1);
        out[0] = (float) (g0 * k);
        out[2] = (float) (g1 * k);
        out[4] = (float) (out[4] * k);
        return out;
    }

    /** Per frame: integrates the lean (wind strength) and gust oscillators over this frame's world-clock step. */
    private static void stepDrive(ClientLevel level) {
        com.solarbiscuit.atmosphera.lib.wind.Wind.global(level, Minecraft.getInstance().getFrameTime(), DRIVE_WIND);
        com.solarbiscuit.atmosphera.gale.wind.GaleWind.calmIfBroken(DRIVE_WIND);
        double u = DRIVE_WIND.strength;
        double ug = DRIVE_WIND.gust;
        if (!driveStarted) {
            driveStarted = true;
            leanX = u;
            gustX = ug;
            leanV = gustV = 0.0;
            lean2X = u;
            gust2X = ug;
            lean2V = gust2V = 0.0;
            return;
        }
        double dt = Math.min(AtmosClock.deltaSeconds(), 0.25);
        int steps = Math.max(1, (int) Math.ceil(dt / (1.0 / 120.0)));
        double h = dt / steps;
        double w2 = DRIVE_OMEGA * DRIVE_OMEGA;
        double c = 2.0 * DRIVE_ZETA * DRIVE_OMEGA;
        double w22 = DRIVE2_OMEGA * DRIVE2_OMEGA;
        double c2 = 2.0 * DRIVE_ZETA * DRIVE2_OMEGA;
        for (int i = 0; i < steps; i++) {
            leanV += (w2 * (u - leanX) - c * leanV) * h;
            leanX += leanV * h;
            gustV += (w2 * (ug - gustX) - c * gustV) * h;
            gustX += gustV * h;
            lean2V += (w22 * (u - lean2X) - c2 * lean2V) * h;
            lean2X += lean2V * h;
            gust2V += (w22 * (ug - gust2X) - c2 * gust2V) * h;
            gust2X += gust2V * h;
        }
    }

    private static void writeHang2(float[] out) {
        boolean swing = GaleConfig.hangingSwing.get() && driveStarted;
        out[0] = swing ? (float) Math.max(0.0, lean2X) : DRIVE_WIND.strength;
        out[1] = swing ? (float) Math.max(0.0, gust2X) : DRIVE_WIND.gust;
    }

    private static void writeHang0(float[] out) {
        if (!GaleConfig.hangingSwing.get()) {
            out[0] = 1f;
            out[1] = 0f;
            out[2] = 1f;
            out[3] = 0f;
            return;
        }
        out[0] = HANG[0];
        out[1] = HANG[1];
        out[2] = HANG[2];
        out[3] = HANG[3];
    }

    private static void writeHang1(float[] out) {
        if (!GaleConfig.hangingSwing.get() || !driveStarted) {
            out[0] = 1f;
            out[1] = 0f;
            out[2] = DRIVE_WIND.strength;
            out[3] = DRIVE_WIND.gust;
            return;
        }
        out[0] = HANG[4];
        out[1] = HANG[5];
        // Overshoot may exceed 1 briefly; gale_offsetR still caps the offset at 0.2 blocks.
        out[2] = (float) Math.max(0.0, leanX);
        out[3] = (float) Math.max(0.0, gustX);
    }

    // ---- Contact (0.3.0) ----
    private static final Object COLUMN_OWNER = new Object();

    /** The client left a level (0.10.3): forget the entities chosen for bending, and (0.11.0) its explosions. */
    public static void forgetLevel() {
        EntityPush.clear();
        Shockwaves.clear();
        Puffs.clear();
        Breeze.clear();
    }

    /** Per frame: the entities near the camera (bending), and the column field kept running for shelter. */
    private static void stepContact() {
        com.solarbiscuit.atmosphera.gale.weather.BannerWind.newFrame();
        com.solarbiscuit.atmosphera.gale.weather.RopeWind.newFrame();
        Minecraft mc = Minecraft.getInstance();
        ClientLevel level = mc.level;
        if (level == null) {
            EntityPush.clear();
            com.solarbiscuit.atmosphera.gale.indoor.IndoorAir.update(mc, false);
            return;
        }
        boolean plants = features[1] != null && features[1].isActive();
        if (plants && GaleConfig.entityBendingOn.get() && GaleConfig.entityBending.get() > 0.0) {
            EntityPush.update(level, mc.gameRenderer.getMainCamera().getPosition(), mc.getFrameTime());
        } else {
            EntityPush.clear();
        }
        boolean leavesOn = features[0] != null && features[0].isActive();
        Shockwaves.step((plants || leavesOn) && GaleConfig.explosionWave.get() && GaleConfig.entityBending.get() > 0.0,
                mc.gameRenderer.getMainCamera().getPosition());
        boolean anyActive = plants || features[0] != null && features[0].isActive()
                || features[2] != null && features[2].isActive();
        if (anyActive && GaleConfig.shelterOn.get() && GaleConfig.shelter.get() > 0.0) {
            com.solarbiscuit.atmosphera.lib.world.ColumnField.use(COLUMN_OWNER, level, 256);
        }
        com.solarbiscuit.atmosphera.gale.indoor.IndoorAir.update(mc, anyActive);
    }

    private static void writeContact(float[] out) {
        out[0] = GaleConfig.entityBendingOn.get() ? GaleConfig.entityBending.get().floatValue() : 0f;
        out[1] = GaleConfig.shelterOn.get() && com.solarbiscuit.atmosphera.lib.world.ColumnField.ready()
                ? GaleConfig.shelter.get().floatValue() : 0f;
        out[2] = GaleConfig.chainSwing.get() ? 1f : 0f;
        out[3] = EntityPush.count;
    }

    private static void writeFlutter(float[] out) {
        double strength = GaleConfig.leafFlutter.get();
        if (strength <= 0.0) {
            return;
        }
        // 8% brightness swing at 100%, more in wind, scaled by the sway amount like the motion.
        out[0] = (float) (strength * 0.08 * (0.4 + 0.6 * DRIVE_WIND.strength) * Math.min(1.0, GaleConfig.amplitude.get()));
        out[1] = 16f;
        out[2] = 24f;
    }

    /** 0.10.8: the LOD refresh rate last given to the lib (-1 = not yet). */
    private static int appliedLodRefresh = -1;

    /**
     * 0.10.8 (lib 0.12.0 setLodRefreshHz): how often NeoVoxy redraws swaying LODs while the camera stands still. The
     * lib's default for waving foliage is every frame, which forced every-frame LOD redraws for the whole family; the
     * {@code lod_sway_refresh} option (0 = every frame) is applied when it changes. 0.11.0: while no LOD moves or shimmers
     * ({@code lod_sway} off, or a sway amount of 0, which scales the sheen too) the rate is the lowest there is, 1 Hz:
     * LODs were still redrawn 30 times a second. Not 0, which means every frame.
     */
    private static void applyLodRefresh() {
        boolean still = !GaleConfig.lodSway.get() || GaleConfig.amplitude.get() <= 0.0;
        int hz = still ? 1 : GaleConfig.lodSwayRefresh.get();
        if (hz != appliedLodRefresh) {
            appliedLodRefresh = hz;
            for (AtmosFeature feature : features) {
                if (feature != null) {
                    com.solarbiscuit.atmosphera.lib.compat.voxy.VoxyBridge.setLodRefreshHz(feature, hz);
                }
            }
        }
    }

    private static void writeLod(float[] out) {
        applyLodRefresh();
        out[0] = GaleConfig.lodSway.get() ? 1f : 0f;
        out[1] = (float) (GaleConfig.lodSwayDistance.get() * Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0);
        out[2] = GaleConfig.lodShimmer.get().floatValue();
    }

    /** LOD helpers (guarded like DECL): zone and pixel weights, and the canopy shading wave. */
    private static final String LOD_DECL = """
            #ifndef GALE_LOD_DECL
            #define GALE_LOD_DECL
            // 1 up to 80% of the LOD sway distance, fading to 0 at it.
            float gale_lodZone(float galeD) {
                return 1.0 - smoothstep(0.8 * gale_Lod.y, gale_Lod.y, galeD);
            }
            // Geometric sway weight: full inside the vanilla-to-LOD transition (it must match vanilla there), past it
            // faded with the motion's size on screen so sub-pixel offsets never shimmer (from 0.6.2 only once no vanilla
            // foliage can be left beside it, see below).
            float gale_lodPixelWeight(float galeD, float galeBlocksPerPixel, float galeAmplitude) {
                if (galeD <= atmos_Lod.y || galeBlocksPerPixel <= 0.0) return 1.0;
                // 0.6.2: vanilla chunks load by horizontal chunk distance, so seen from above or at chunk corners
                // vanilla foliage reaches past the transition end (a 3D distance) and keeps its sub-pixel sway. Measured:
                // it changed 2.5x as much between two moments as the still LOD foliage next to it. The motion now stays
                // at full weight past the end and eases out over half a transition width (the 0.1.5 sheen ramp).
                float galeNear = 1.0 - smoothstep(atmos_Lod.y, 1.5 * atmos_Lod.y, galeD);
                return max(galeNear, smoothstep(0.25, 0.5, galeAmplitude / (galeD * galeBlocksPerPixel)));
            }
            #endif
            """;

    /**
     * Shared by the vertex, fragment and LOD stages (guarded): the travelling waves, the gust field and the canopy
     * light wave. Reads only frame slots, so it compiles wherever the AtmosFrame block does.
     */
    private static final String WAVE_DECL = """
            #ifndef GALE_WAVE_DECL
            #define GALE_WAVE_DECL
            // 0.11.0: the spatial frequencies (radians per block) are whole cycles per 4096 blocks, the wrap of
            // atmos_worldPos; the plain 0.45, 0.83, 0.61, 0.7, 0.4 and 0.08 before made every phase jump once when the
            // camera crossed a wrap. 293, 541, 398, 456, 261 and 52 cycles: within 0.3% of the old values.
            const float GALE_K_WAVE = 0.44945637;
            const float GALE_K_X2 = 0.82988361;
            const float GALE_K_Z2 = 0.61052435;
            const float GALE_K_Z3 = 0.69949524;
            const float GALE_K_X3 = 0.40036899;
            const float GALE_K_BAND = 0.07976700;
            // 0.11.0: the sway and the sheen of one vertex share the gust value (8 hashes), and on leaves the along-wind
            // wave too (the sheen's frequency is the leaves' own). Filled by gale_offsetRS; the sheen computes what is
            // missing (pinned vertices, the fragment stage).
            float gale_GustMemo = 0.0;
            bool gale_GustKnown = false;
            float gale_WaveMemo = 0.0;
            bool gale_WaveKnown = false;
            // 0.12.0: how much of the sheen this vertex shows (placed leaves move less, so they shine less).
            float gale_SheenScale = 1.0;
            // Travelling waves run along four fixed axes (+x, -x, +z, -z), weighted by how much the wind points along
            // each (the weights sum to 1). A wave along the wind vector itself shifts its phase by 0.45 |p| dTheta when
            // the wind turns; world positions are thousands of blocks, so every gust veer made foliage race at 20-250x
            // speed (Gale 0.1.0-0.1.7). Turning the wind now only moves the weights, slowly.
            // The weights are computed once per frame on the CPU (lib 0.4.0 atmos_WindAxes, audit R3); same formula.
            vec4 gale_axisWeights() {
                return atmos_WindAxes;
            }
            // sum over the axes of w_k * sin(base - along_k * k), with along_k = (x, -x, z, -z)
            float gale_travel(vec4 galeW, vec2 galeXZ, float galeBase, float galeK) {
                vec4 galeAlong = vec4(galeXZ.x, -galeXZ.x, galeXZ.y, -galeXZ.y) * galeK;
                return dot(galeW, sin(vec4(galeBase) - galeAlong));
            }
            // 0.5.0 gust patches: hashed value noise on a lattice that repeats every 4096 blocks (the atmos_worldPos
            // wrap), so the camera crossing the wrap shows no seam. galeMask = 4096 / cell - 1.
            float gale_hash(ivec2 galeC) {
                uvec2 galeU = uvec2(galeC);
                uint galeH = (galeU.x * 73856093u) ^ (galeU.y * 19349663u);
                galeH = (galeH ^ (galeH >> 13u)) * 1274126177u;
                galeH ^= galeH >> 16u;
                return float(galeH & 65535u) * (1.0 / 65535.0);
            }
            float gale_value(vec2 galeQ, float galeCell, int galeMask) {
                vec2 galeG = galeQ / galeCell;
                vec2 galeF = floor(galeG);
                vec2 galeT = galeG - galeF;
                galeT = galeT * galeT * (3.0 - 2.0 * galeT);
                ivec2 galeI = ivec2(galeF);
                float galeA = gale_hash(galeI & galeMask);
                float galeB = gale_hash((galeI + ivec2(1, 0)) & galeMask);
                float galeC = gale_hash((galeI + ivec2(0, 1)) & galeMask);
                float galeD = gale_hash((galeI + ivec2(1, 1)) & galeMask);
                return mix(mix(galeA, galeB, galeT.x), mix(galeC, galeD, galeT.x), galeT.y);
            }
            // Irregular gust patches drifting downwind, about -1 (lull) to 1 (gust). Two octaves (32 and 16 blocks)
            // scrolled separately by the CPU (gale_Gust), the fine one faster and a little across the wind, so patches
            // change shape as they travel instead of sliding like a stencil.
            float gale_gustField(vec2 galeXZ) {
                float galeV = 0.65 * gale_value(galeXZ - gale_Gust.xy, 32.0, 127)
                        + 0.35 * gale_value(galeXZ - gale_Gust.zw, 16.0, 255);
                return smoothstep(0.3, 0.7, galeV) * 2.0 - 1.0;
            }
            // The gust envelope: the patches, or the 0.1.x travelling sine (about 78 blocks) when they are off.
            float gale_gust(vec4 galeAxes, vec2 galeXZ, float galeCycle) {
                return gale_Field.x > 0.5 ? gale_gustField(galeXZ) : gale_travel(galeAxes, galeXZ, galeCycle * 7.0, GALE_K_BAND);
            }
            // How strongly the gust envelope shows, from the gust drive (0..1). Patches show in any breeze (30%) and
            // grow with gusts; the 0.1.x bands only show during gusts, as before.
            float gale_gustWeight(float galeDrive) {
                return gale_Field.x > 0.5 ? 0.3 + 0.7 * galeDrive : galeDrive;
            }
            // 0.11.0 local gusts: 0..1 (up to 1.5 with the strength slider) at a position relative to the camera (x, z).
            // One test against the circle round all of them sends most of the world away. The sum is shared by the sway
            // and the sheen of a vertex like the gust value.
            float gale_PuffMemo = 0.0;
            bool gale_PuffKnown = false;
            float gale_puffOne(vec4 galeE, vec2 galeRel) {
                vec2 galeD = galeRel - galeE.xy;
                float galeQ = max(1.0 - dot(galeD, galeD) * galeE.z, 0.0);
                return galeE.w * galeQ * galeQ * (3.0 - 2.0 * galeQ);
            }
            float gale_puff(vec2 galeRel) {
                vec2 galeD = galeRel - gale_PuffBound.xy;
                if (dot(galeD, galeD) >= gale_PuffBound.z) return 0.0;
                return min(gale_puffOne(gale_Puff0, galeRel) + gale_puffOne(gale_Puff1, galeRel)
                        + gale_puffOne(gale_Puff2, galeRel) + gale_puffOne(gale_Puff3, galeRel), 1.5);
            }
            // Wind waves of light over canopies and fields: gale_offset's along-wind term (about 14 blocks) and its
            // gust envelope, the parts of the motion that read as light rolling over foliage. About -1..1.
            float gale_canopyWave(vec3 galeP) {
                vec4 galeAxes = gale_axisWeights();
                float galeCycle = gale_Wave.x * 0.0314159265;
                float galeGust = gale_GustKnown ? gale_GustMemo : gale_gust(galeAxes, galeP.xz, galeCycle);
                float galeMain = gale_WaveKnown ? gale_WaveMemo
                        : gale_travel(galeAxes, galeP.xz, galeCycle * 110.0, GALE_K_WAVE);
                float galeEnergy = min((0.3 + 1.1 * atmos_Wind.z) * gale_Wave.z, 1.5);
                float galeWeight = gale_gustWeight(atmos_Wind.w);
                if (gale_Field.x > 0.5) {
                    // 0.5.2: like the sway, the along-wind ripples are strongest inside a gust patch and fade
                    // between them (cat's paws), on top of the patch's own light.
                    galeMain *= 0.5 + galeWeight * (0.5 + 0.5 * galeGust);
                }
                // 0.11.0: a local gust carries a bright front with it.
                float galePuff = gale_PuffKnown ? gale_PuffMemo : gale_puff(galeP.xz - atmos_CameraPos.xz);
                return (0.6 * galeMain + 0.4 * galeGust * galeWeight + 0.5 * galePuff) * galeEnergy * gale_Wave.y;
            }
            #endif
            """;

    /**
     * Shared by the four features (guarded, so it is declared once whichever are active). Returns the offset of a
     * vertex at world position {@code p}. Phases use whole cycles per 200 s of sway time, so the wrap is seamless;
     * the spatial terms make neighbouring blocks move slightly out of step, as wind passing over them would.
     */
    private static final String DECL = """
            #ifndef GALE_DECL
            #define GALE_DECL
            // (gale_axisWeights, gale_travel and the gust field are in WAVE_DECL, declared before this.)
            // Offsets stay within 0.2 blocks (Xenon's section culling margin).
            vec3 gale_cap(vec3 galeOff) {
                float galeLenSq = dot(galeOff, galeOff);
                return galeLenSq > 0.04 ? galeOff * (0.2 * inversesqrt(galeLenSq)) : galeOff;
            }
            // galeR0 = (gain, lag) of the n1 and n2 terms, galeR1 = (gain, lag) of the n1+n2 term, strength, gust.
            // gale_offset passes the identity (1, 0, 1, 0), (1, 0, wind strength, gust): the 0.1.x motion exactly.
            // galeScale (0.3.0): shelter and chain lever, applied before the 0.2-block cap.
            vec3 gale_offsetRS(vec3 galeP, float galeN1, float galeN2, float galeAmp, float galeLean, float galeWindy,
                               vec4 galeR0, vec4 galeR1, float galeScale) {
                // 0.11.0: nothing moves at a sway amount or scale of 0 (the slider at 0%, chains held still).
                if (gale_Wave.y * galeScale <= 0.0) return vec3(0.0);
                vec2 galeDir = atmos_Wind.xy;
                vec4 galeAxes = gale_axisWeights();
                float galeCycle = gale_Wave.x * 0.0314159265;
                float galeAlt = clamp((galeP.y - gale_Wave.w) * 0.0104, 0.0, 0.6);
                float galeEnergy = mix(0.6, (0.3 + 1.1 * galeR1.z) * gale_Wave.z * (1.0 + galeAlt), galeWindy);
                float galeP1 = galeCycle * galeN1;
                float galeP2 = galeCycle * galeN2 + galeP.x * GALE_K_X2 - galeP.z * GALE_K_Z2 + galeP.y * 0.5;
                float galeP3 = galeCycle * (galeN1 + galeN2) + galeP.z * GALE_K_Z3 - galeP.x * GALE_K_X3 + 1.7;
                gale_GustMemo = gale_gust(galeAxes, galeP.xz, galeCycle);
                gale_GustKnown = true;
                float galeGust = 0.75 + 0.5 * gale_gustWeight(galeR1.w) * (0.5 + 0.5 * gale_GustMemo);
                float galeWave = gale_travel(galeAxes, galeP.xz, galeP1 - galeR0.y, GALE_K_WAVE);
                if (galeN1 == 110.0 && galeR0.y == 0.0) {
                    gale_WaveMemo = galeWave;
                    gale_WaveKnown = true;
                }
                float galeMain = (0.65 * galeR0.x * galeWave
                        + 0.35 * galeR0.z * sin(galeP2 - galeR0.w)) * galeGust + galeLean * galeR1.z;
                // 0.11.0: inside a local gust everything sways harder and leans downwind (plants most, leaves a little,
                // water plants hardly); the 0.2-block cap below still holds.
                gale_PuffMemo = gale_puff(galeP.xz - atmos_CameraPos.xz);
                gale_PuffKnown = true;
                float galePuff = gale_PuffMemo * galeWindy;
                galeEnergy *= 1.0 + 0.6 * galePuff;
                galeMain += (0.6 + 2.7 * galeLean) * galePuff;
                vec2 galeXZ = galeDir * galeMain + vec2(-galeDir.y, galeDir.x) * (0.3 * galeR1.x * sin(galeP3 - galeR1.y));
                vec3 galeOff = vec3(galeXZ.x, 0.12 * galeR1.x * sin(galeP3 - galeR1.y + galeP1 - GALE_K_WAVE * (galeP.x + galeP.z)), galeXZ.y) * (galeAmp * galeEnergy * gale_Wave.y * galeScale);
                return gale_cap(galeOff);
            }
            vec3 gale_offsetR(vec3 galeP, float galeN1, float galeN2, float galeAmp, float galeLean, float galeWindy,
                              vec4 galeR0, vec4 galeR1) {
                return gale_offsetRS(galeP, galeN1, galeN2, galeAmp, galeLean, galeWindy, galeR0, galeR1, 1.0);
            }
            vec3 gale_offsetS(vec3 galeP, float galeN1, float galeN2, float galeAmp, float galeLean, float galeWindy,
                              float galeScale) {
                return gale_offsetRS(galeP, galeN1, galeN2, galeAmp, galeLean, galeWindy, vec4(1.0, 0.0, 1.0, 0.0),
                        vec4(1.0, 0.0, atmos_Wind.z, atmos_Wind.w), galeScale);
            }
            vec3 gale_offset(vec3 galeP, float galeN1, float galeN2, float galeAmp, float galeLean, float galeWindy) {
                return gale_offsetS(galeP, galeN1, galeN2, galeAmp, galeLean, galeWindy, 1.0);
            }
            // 0.12.0: four random numbers (0..1) of the block column a hanging vertex belongs to. galeSide says which half of
            // its block the vertex is on, so a vertex on the edge of two columns still finds its own, and models may reach
            // 0.4 blocks out of theirs. Columns repeat every 4096 blocks, the wrap of atmos_worldPos.
            vec4 gale_strand(vec2 galeXZ, uint galeSide) {
                vec2 galeHalf = vec2(float(galeSide & 1u), float(galeSide >> 1u));
                uvec2 galeC = uvec2(ivec2(floor(galeXZ + 0.4 - 0.8 * galeHalf)) & 4095);
                uint galeH = (galeC.x * 73856093u) ^ (galeC.y * 19349663u);
                galeH = (galeH ^ (galeH >> 13u)) * 1274126177u;
                galeH = (galeH ^ (galeH >> 15u)) * 2246822519u;
                galeH ^= galeH >> 16u;
                return vec4(uvec4(galeH, galeH >> 8u, galeH >> 16u, galeH >> 24u) & 255u) * (1.0 / 255.0);
            }
            // Shelter (0.3.0): sway is reduced (to 35% at full strength) under a sun-casting block more than half a
            // block above the vertex, from the column field's caster top; 1 without field data or on LODs.
            float gale_shelter(vec3 galeRel) {
            #ifdef ATMOS_COLUMN_FIELD
                if (gale_Contact.y > 0.0) {
                    float galeTop = atmos_columnTop(galeRel);
                    if (galeTop > -1e8) {
                        float galeY = galeRel.y + atmos_CameraPos.y;
                        return 1.0 - 0.65 * gale_Contact.y * smoothstep(galeY + 0.5, galeY + 2.5, galeTop);
                    }
                }
            #endif
                return 1.0;
            }
            """ + com.solarbiscuit.atmosphera.gale.indoor.IndoorAir.GLSL_READ + """
            // The sway left at a vertex: by the air of its room (0.13.0, near the camera), else by the roof over it.
            // galeSide as in gale_strand, 4 for a vertex that belongs to no block in particular; galeUp: which block a vertex
            // on a horizontal edge belongs to (-0.01 the lower, 0.01 the upper).
            float gale_shelterAt(vec3 galeRel, uint galeSide, float galeUp) {
            #ifdef GALE_AIR
                if (gale_Contact.y > 0.0) {
                    vec3 galeP = atmos_worldPos(galeRel);
                    vec2 galeHalf = vec2(float(galeSide & 1u), float((galeSide >> 1u) & 1u));
                    vec2 galeXZ = galeP.xz + (galeSide == 4u ? vec2(0.01) : 0.4 - 0.8 * galeHalf);
                    float galeAir = gale_air(galeRel, floor(vec3(galeXZ.x, galeP.y + galeUp, galeXZ.y)));
                    // Indoors the light of passing gusts fades with the sway.
                    gale_SheenScale = galeAir;
                    return galeAir;
                }
            #endif
                return gale_shelter(galeRel);
            }
            // 0.13.0: an offset turned from the wind's direction to that of the draft, after gale_shelterAt.
            vec3 gale_turn(vec3 galeOff) {
            #ifdef GALE_AIR
                return vec3(gale_AirTurn.x * galeOff.x - gale_AirTurn.y * galeOff.z, galeOff.y,
                        gale_AirTurn.y * galeOff.x + gale_AirTurn.x * galeOff.z);
            #else
                return galeOff;
            #endif
            }
            // Entity bending (0.3.0): pushed away from the entity's axis and a little down, with a smooth radial
            // falloff from 40% of its radius to radius + 0.5 blocks. Safe at zero distance (no direction there).
            // 0.6.0: w packs radius + 2 * round(7 * intensity) (radius < 2, intensity 0.6..1 from the entity's speed).
            vec3 gale_pushOne(vec4 galeE, vec3 galeRel) {
                if (galeE.w <= 0.0) return vec3(0.0);
                float galeK = floor(galeE.w * 0.5);
                float galeRad = galeE.w - 2.0 * galeK;
                vec3 galeD = galeRel - galeE.xyz;
                if (galeD.y < -0.5 || galeD.y > 2.5) return vec3(0.0);
                // 0.10.6: outside radius + 0.5 the falloff is exactly 0; test it before the square root.
                float galeMaxR = galeRad + 0.5;
                float galeDistSq = dot(galeD.xz, galeD.xz);
                if (galeDistSq >= galeMaxR * galeMaxR) return vec3(0.0);
                float galeDist = sqrt(galeDistSq);
                float galeF = 1.0 - smoothstep(galeRad * 0.4, galeMaxR, galeDist);
                if (galeF <= 0.0) return vec3(0.0);
                vec2 galeDir = galeD.xz / max(galeDist, 1e-3) * min(galeDist * 1000.0, 1.0);
                return vec3(galeDir.x * 0.25, -0.12, galeDir.y * 0.25) * (galeF * galeK * (1.0 / 7.0));
            }
            // 0.6.0 explosion shockwave: w packs floor(R) * 32 + front (R: final radius, front < 32). A pulse a few
            // blocks wide rides just behind the front, pushing plants outward and a little down; strength fades as
            // the front grows. Plants spring back once it has passed.
            vec3 gale_blastOne(vec4 galeB, vec3 galeRel) {
                if (galeB.w <= 0.0) return vec3(0.0);
                float galeR = floor(galeB.w * (1.0 / 32.0));
                if (galeR < 1.0) return vec3(0.0);
                float galeFront = galeB.w - 32.0 * galeR;
                vec3 galeD = galeRel - galeB.xyz;
                if (abs(galeD.y) > galeR) return vec3(0.0);
                // 0.11.0: the pulse is 0 outside front - 3 .. front + 0.5; test that before the square root.
                float galeDistSq = dot(galeD.xz, galeD.xz);
                float galeIn = max(galeFront - 3.0, 0.0);
                if (galeDistSq >= (galeFront + 0.5) * (galeFront + 0.5) || galeDistSq < galeIn * galeIn) return vec3(0.0);
                float galeDist = sqrt(galeDistSq);
                float galePulse = smoothstep(galeFront - 3.0, galeFront - 0.5, galeDist)
                        * (1.0 - smoothstep(galeFront - 0.5, galeFront + 0.5, galeDist));
                if (galePulse <= 0.0) return vec3(0.0);
                float galeT = galeFront / galeR;
                float galeS = max(1.0 - galeT * galeT, 0.0);
                vec2 galeDir = galeD.xz / max(galeDist, 1e-3) * min(galeDist * 1000.0, 1.0);
                return vec3(galeDir.x * 0.3, -0.1, galeDir.y * 0.3) * (galeS * galeS * galePulse);
            }
            vec3 gale_blast(vec3 galeRel) {
                vec3 galeSum = gale_blastOne(gale_Blast0, galeRel);
                if (gale_Field.w > 1.5) {
                    galeSum += gale_blastOne(gale_Blast1, galeRel) + gale_blastOne(gale_Blast2, galeRel)
                            + gale_blastOne(gale_Blast3, galeRel);
                }
                return galeSum;
            }
            // 0.12.0: the bend weight of a plant vertex, 0 to 1.5 (BendProfile: 0 at the root, most at the top).
            float gale_bendWeight(uint galeQ) {
                return float(galeQ - 1u) * (1.5 / 14.0);
            }
            // 0.6.0 arc: a stem bent sideways by d gets shorter by about |d|^2 / 2L (L = 1 block for plants, so it
            // stays a pure function of the offset and cannot crack); galeSign -1 drops a plant's tip, a positive
            // 1/L raises a pendulum. Re-capped at 0.2 blocks.
            vec3 gale_arc(vec3 galeOff, float galeSign) {
                galeOff.y += 0.5 * galeSign * dot(galeOff.xz, galeOff.xz);
                return gale_cap(galeOff);
            }
            vec3 gale_push(vec3 galeRel) {
                // 0.11.0: entities are picked within 32 blocks of the camera and reach 2 blocks (2.5 up), so a plant more
                // than 38 blocks away is never pushed.
                if (dot(galeRel, galeRel) > 1444.0) return vec3(0.0);
                vec3 galeSum = gale_pushOne(gale_Push0, galeRel) + gale_pushOne(gale_Push1, galeRel)
                        + gale_pushOne(gale_Push2, galeRel) + gale_pushOne(gale_Push3, galeRel);
                if (gale_Contact.w > 4.5) {
                    galeSum += gale_pushOne(gale_Push4, galeRel) + gale_pushOne(gale_Push5, galeRel)
                            + gale_pushOne(gale_Push6, galeRel) + gale_pushOne(gale_Push7, galeRel);
                }
                return galeSum;
            }
            #endif
            """;
}
