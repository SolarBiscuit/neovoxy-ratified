package me.cortex.voxy.client.mixin.iris;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.jellysquid.mods.sodium.client.render.chunk.ChunkRenderMatrices;
import net.minecraft.client.Camera;
//? if 1.21.1
//import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.LightTexture;

import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import com.mojang.blaze3d.vertex.PoseStack;

@Mixin(LevelRenderer.class)
public class MixinLevelRenderer {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "renderLevel", at = @At("HEAD"))
    private void voxy$injectIrisCompat(
            //? if 1.21.1
            //DeltaTracker tickCounter,
            //? if 1.20.1 {
            PoseStack matrices,
            float tickDelta,
            long limitTime,
            //?}
            boolean renderBlockOutline,
            Camera camera,
            GameRenderer gameRenderer,
            LightTexture lightTexture,
            //? if 1.21.1
            //Matrix4f positionMatrix,
            Matrix4f projectionMatrix,
            CallbackInfo ci) {
        //? if 1.20.1 {
        Matrix4f positionMatrix = matrices.last().pose();
        //?}
        if (IrisUtil.irisShaderPackEnabled()) {
            var renderer = ((IGetVoxyRenderSystem) this).voxy$getRenderSystem();
            if (renderer != null) {
                var pos = camera.getPosition();
                var target = this.minecraft.getMainRenderTarget();
                int width = target != null ? target.width : 0;
                int height = target != null ? target.height : 0;
                IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = new IrisUtil.CapturedViewportParameters(new ChunkRenderMatrices(projectionMatrix, positionMatrix), width, height, pos.x, pos.y, pos.z);
            }
        }
    }

    @Inject(method = "renderLevel", at = @At("RETURN"))
    private void voxy$restoreViewportAndFallback(
            PoseStack matrices,
            float tickDelta,
            long limitTime,
            boolean renderBlockOutline,
            Camera camera,
            GameRenderer gameRenderer,
            LightTexture lightTexture,
            Matrix4f projectionMatrix,
            CallbackInfo ci) {
        if (!IrisUtil.irisShaderPackEnabled()) {
            return;
        }
        var renderer = ((IGetVoxyRenderSystem) this).voxy$getRenderSystem();
        if (renderer != null) {
            var pos = camera.getPosition();
            renderer.renderUnpatchedIrisFallback(projectionMatrix, matrices.last().pose(), pos.x, pos.y, pos.z);
        }
    }
}
