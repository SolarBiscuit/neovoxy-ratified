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
        if (fogMode == FogMode.FOG_SKY && !shortRangeFog) {
            if (closedIn) return;
            RenderSystem.setShaderFogStart(0.0f);
            RenderSystem.setShaderFogEnd(VoxyConfig.CONFIG.skyFogDistance * 16.0f);
            return;
        }

        if (fogMode != FogMode.FOG_TERRAIN) return;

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
