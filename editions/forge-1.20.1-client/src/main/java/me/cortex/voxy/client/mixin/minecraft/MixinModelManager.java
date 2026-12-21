package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.model.ModelManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Resource reload (F3+T, pack changes): ModelManager.apply replaces the baked models and closes the old sprite images
 * (NativeImage.close frees their native memory) before LevelRenderer.allChanged, where Voxy used to stop its renderer.
 * The LOD model bake thread could still be reading those sprites, a native access violation with high-res packs. Stop
 * the renderer (which joins the bake thread) first; allChanged recreates it after the reload as before.
 */
@Mixin(ModelManager.class)
public class MixinModelManager {
    @Inject(method = "apply", at = @At("HEAD"), require = 0)
    private void voxy$stopBakingBeforeModelsChange(CallbackInfo ci) {
        try {
            var levelRenderer = Minecraft.getInstance().levelRenderer;
            if (levelRenderer instanceof IGetVoxyRenderSystem holder && holder.voxy$getRenderSystem() != null) {
                holder.voxy$shutdownRenderer();
            }
        } catch (Throwable t) {
            Logger.error("Failed to stop the Voxy renderer before the model reload", t);
        }
        //1.47.4: the distant bogey meshes hold UVs into the atlas this reload replaces
        try {
            me.cortex.voxy.client.compat.create.DistantBogeyMeshes.clear();
        } catch (Throwable t) {
            Logger.error("Failed to clear the distant bogey meshes before the model reload", t);
        }
    }
}
