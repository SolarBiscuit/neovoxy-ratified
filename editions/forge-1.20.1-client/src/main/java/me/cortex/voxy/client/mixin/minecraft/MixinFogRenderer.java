package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;

import net.minecraft.client.Camera;
import net.minecraft.client.renderer.FogRenderer;
import net.minecraft.client.renderer.FogRenderer.FogMode;

import net.minecraft.world.level.material.FogType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.systems.RenderSystem;

@Mixin(value = FogRenderer.class, remap = true)
public class MixinFogRenderer {
    //Under-water fog colour, reused (setupFog runs on the render thread only)
    @Unique
    private static final float[] voxy$waterFogColour = new float[4];

    //1.46.1: close-in (fog end / view distance) at or below which another mod's fog is honoured exactly, and from which
    // it is released completely (Atmosphera: swamp 0.6, jungle/rainforest/dark forest 0.75, taiga 0.85; rain x0.65,
    // thunder about x0.45, sandstorm 0.3, dawn mist down to x0.4)
    @Unique
    private static final float VOXY$CLOSE_IN_FULL = 0.3f;
    @Unique
    private static final float VOXY$CLOSE_IN_MILD = 0.65f;

    /** 0 = honour the closed-in fog exactly, 1 = release it (clear air), smooth in between. */
    @Unique
    private static float voxy$closeInRelease(float closeIn) {
        float t = Math.max(0.0f, Math.min(1.0f, (closeIn - VOXY$CLOSE_IN_FULL) / (VOXY$CLOSE_IN_MILD - VOXY$CLOSE_IN_FULL)));
        return t * t * (3.0f - 2.0f * t);
    }

    @Inject(
        method = "setupFog(Lnet/minecraft/client/Camera;Lnet/minecraft/client/renderer/FogRenderer$FogMode;FZF)V",
        at = @At("TAIL")
    )
    private static void voxy$overrideFog(
        Camera camera,
        FogMode fogMode,
        float viewDistance,
        boolean thickFog,
        float tickDelta,
        CallbackInfo ci
    ) {
        var vrs = IGetVoxyRenderSystem.getNullable();
        if (vrs == null || IrisUtil.irisShaderPackEnabled()) return;
        //Blindness and Darkness: LODs are not drawn (VoxyRenderSystem), so vanilla's fog stays exactly as it was set
        if (VoxyRenderSystem.visionEffectPresent()) return;

        float originalStart = RenderSystem.getShaderFogStart();
        float originalEnd = RenderSystem.getShaderFogEnd();
        boolean shortRangeFog = originalEnd < 10.0f;
        boolean clearAir = camera.getFluidInCamera() == FogType.NONE && !shortRangeFog && !thickFog;
        //1.45.1: another mod closed the fog in (Forge's fog event runs before this TAIL: Atmosphera's rain, mist, biome
        // fog and sandstorm) when its end is below vanilla's view distance. Its fog is then honoured exactly: vanilla
        // keeps the start and end the mod set, and the LOD composite uses the same ones, so terrain and LODs fog alike
        // (1.45.0 pushed vanilla's end out to the LOD range times the close-in factor and the LODs ignored it).
        boolean closedIn = clearAir && originalEnd < viewDistance * 0.999f;

        // Adjust sky fog so it always looks smooth and doesn't change with render distance
        //1.48.0 (H9): only in clear air. Under water and in thick fog (boss fog) the sky keeps vanilla's fog; it was
        // pushed out to the sky fog distance, so the sky showed clear above foggy water
        if (fogMode == FogMode.FOG_SKY && !shortRangeFog) {
            if (closedIn || !clearAir) return;
            RenderSystem.setShaderFogStart(0.0f);
            RenderSystem.setShaderFogEnd(VoxyConfig.CONFIG.skyFogDistance * 16.0f);
            return;
        }

        if (fogMode != FogMode.FOG_TERRAIN) return;

        //1.46.1: a mild close-in is released. Atmosphera's biome fog scales vanilla's fog to 0.6-0.9 of the view distance
        // in forests, jungles, swamps and taiga. Honoured as is, vanilla terrain faded to the fog colour at its own edge
        // while the LODs right behind it did not (a haze provider owns the LOD fog), a pale ring at the hand-over.
        // The close-in is now released by how mild it is: fully below FULL (rain, thunder, sandstorm, dawn mist: a real
        // fog wall), not at all from MILD up (biome fog: clear air, the provider's haze carries the look). In between,
        // start and end move out by 1 / (1 - release), smoothly, so weather easing in never pops (near release 1 that is
        // up to 1000 times: a fog nobody sees, which is what lets it end without a step). Whatever stays, vanilla
        // and the LODs get the same fog (exact, NormalRenderPipeline.applyFogUniforms), so there is no ring either way.
        float closeIn = closedIn ? Math.max(0.0f, originalEnd) / Math.max(viewDistance, 1.0f) : 1.0f;
        float release = closedIn ? voxy$closeInRelease(closeIn) : 1.0f;
        if (closedIn && release >= 0.999f) {
            closedIn = false;
        } else if (closedIn && release > 0.0f) {
            float push = 1.0f / (1.0f - release);
            originalStart *= push;
            originalEnd *= push;
            RenderSystem.setShaderFogStart(originalStart);
            RenderSystem.setShaderFogEnd(originalEnd);
        }
        vrs.setCapturedCloseIn(closeIn, release);

        float capturedEnd = clearAir && !closedIn
                ? Math.max(originalStart + 1.01f, VoxyConfig.CONFIG.skyFogDistance * 16.0f)
                : originalEnd;
        float[] capturedColor = RenderSystem.getShaderFogColor();
        if (camera.getFluidInCamera() == FogType.WATER) {
            capturedEnd = Math.max(capturedEnd, originalEnd * 1.18f);
            float average = (capturedColor[0] + capturedColor[1] + capturedColor[2]) / 3.0f;
            float[] water = voxy$waterFogColour;
            water[0] = capturedColor[0] * 0.86f + average * 0.14f;
            water[1] = capturedColor[1] * 0.86f + average * 0.14f;
            water[2] = capturedColor[2] * 0.86f + average * 0.14f;
            water[3] = capturedColor.length > 3 ? capturedColor[3] : 1.0f;
            capturedColor = water;
        }
        vrs.setCapturedFog(originalStart, capturedEnd, capturedColor, !clearAir, closedIn);

        if (clearAir && !closedIn) {
            RenderSystem.setShaderFogStart(Float.MAX_VALUE);
            RenderSystem.setShaderFogEnd(Float.MAX_VALUE);
        }
    }
}
