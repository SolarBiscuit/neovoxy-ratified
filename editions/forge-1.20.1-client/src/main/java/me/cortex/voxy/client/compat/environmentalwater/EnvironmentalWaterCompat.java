package me.cortex.voxy.client.compat.environmentalwater;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraftforge.client.extensions.common.IClientFluidTypeExtensions;
import net.minecraft.world.level.material.Fluids;
import org.lwjgl.system.MemoryUtil;

import static org.lwjgl.opengl.GL33.glBindSampler;
import static org.lwjgl.opengl.GL45.glBindTextureUnit;

/**
 * Water texture pack compatibility (Environmental Water and any other pack that replaces the water texture or colours
 * water per biome and height through Polytone/OptiFine colormaps).
 * <ul>
 * <li>LOD water samples the live vanilla water sprite from the block atlas (current animation frame, vanilla mipmaps)
 * in world space, 16 texels per block at every LOD, instead of the single frame baked into the Voxy atlas.</li>
 * <li>LOD water colours are sampled at the water's height (sea level) instead of the generic LOD tint height, so
 * height-dependent water colormaps match the vanilla water next to them.</li>
 * </ul>
 * No compile or runtime dependency on the pack; it only follows whatever the resource packs provide.
 */
public final class EnvironmentalWaterCompat {
    /** Texture unit of the vanilla block atlas in the LOD translucent pass (quads.frag {@code vanillaBlockAtlas}). */
    public static final int ATLAS_UNIT = 6;

    private static volatile BlockPos lastSamplePos = new BlockPos(0, 62, 0);//immutable, sea level hardly ever changes

    private EnvironmentalWaterCompat() {
    }

    public static boolean enabled() {
        return VoxyConfig.CONFIG.environmentalWaterCompatibility;
    }

    private static ResourceLocation stillTexture() {
        try {
            return IClientFluidTypeExtensions.of(Fluids.WATER).getStillTexture();
        } catch (Throwable t) {
            return new ResourceLocation("minecraft", "block/water_still");
        }
    }

    /** Scene uniform {@code liveWaterSprite}: the sprite's UV rectangle in the block atlas, or zeros when off. */
    public static void writeSprite(long ptr) {
        float u0 = 0, v0 = 0, u1 = 0, v1 = 0;
        if (enabled()) {
            try {
                TextureAtlasSprite sprite = Minecraft.getInstance().getModelManager()
                        .getAtlas(TextureAtlas.LOCATION_BLOCKS).getSprite(stillTexture());
                u0 = sprite.getU0();
                v0 = sprite.getV0();
                u1 = sprite.getU1();
                v1 = sprite.getV1();
            } catch (Throwable ignored) {
            }
        }
        MemoryUtil.memPutFloat(ptr, u0);
        MemoryUtil.memPutFloat(ptr + 4, v0);
        MemoryUtil.memPutFloat(ptr + 8, u1);
        MemoryUtil.memPutFloat(ptr + 12, v1);
    }

    /** voxyDebug.z: 1 when the live water sprite should be used (Voxy's own shader only, never a patched pack). */
    public static float shaderFlag() {
        return liveTextureActive() ? 1.0f : 0.0f;
    }

    //Shader-pack (Oculus) translucent programs bind the pack's samplers from unit 6 up and do not declare the atlas
    private static boolean liveTextureActive() {
        return enabled() && !me.cortex.voxy.client.core.util.IrisUtil.irisShaderPackEnabled();
    }

    public static void bindAtlas() {
        if (!liveTextureActive()) {
            return;
        }
        int id = Minecraft.getInstance().getTextureManager().getTexture(TextureAtlas.LOCATION_BLOCKS).getId();
        glBindSampler(ATLAS_UNIT, 0);//the atlas's own filtering and mipmaps, exactly as vanilla samples it
        glBindTextureUnit(ATLAS_UNIT, id);
    }

    public static void unbindAtlas() {
        if (!liveTextureActive()) {
            return;
        }
        glBindTextureUnit(ATLAS_UNIT, 0);
    }

    /** Where water colours are sampled: one block below sea level, the height of ocean, river and most lake surfaces. */
    public static BlockPos waterSamplePos() {
        var level = Minecraft.getInstance().level;
        int y = 62;
        if (level != null) {
            y = Math.max(level.getMinBuildHeight(), Math.min(level.getMaxBuildHeight() - 1, level.getSeaLevel() - 1));
        }
        var pos = lastSamplePos;
        if (pos.getY() != y) lastSamplePos = pos = new BlockPos(0, y, 0);
        return pos;
    }
}
