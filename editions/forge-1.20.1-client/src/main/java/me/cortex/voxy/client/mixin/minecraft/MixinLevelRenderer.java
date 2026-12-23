package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.VoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(LevelRenderer.class)
public abstract class MixinLevelRenderer implements IGetVoxyRenderSystem {
    @Shadow private @Nullable ClientLevel level;
    @Unique private VoxyRenderSystem renderer;
    @Unique private int voxy$generation;

    @Override
    public VoxyRenderSystem voxy$getRenderSystem() {
        return this.renderer;
    }

    @Inject(method = "allChanged()V", at = @At("HEAD"))
    private void voxy$reloadShaderPackOnce(CallbackInfo ci) {
        if (!me.cortex.voxy.client.config.VoxyConfigScreenPages.consumeShaderReloadRequest()) return;
        this.voxy$shutdownRenderer();//Recreated below; it would rebuild its pipeline for the new pack first
        me.cortex.voxy.client.core.util.IrisUtil.reloadLogged();
    }

    @Inject(method = "allChanged()V", at = @At("RETURN"))
    private void voxy$reloadVoxyRenderer(CallbackInfo ci) {
        this.voxy$shutdownRenderer();
        if (this.level != null) {
            ClientLevel scheduledLevel = this.level;
            int generation = this.voxy$generation;
            Minecraft.getInstance().execute(() -> {
                if (this.voxy$generation != generation) {
                    return;
                }
                if (this.level == scheduledLevel && this.renderer == null) {
                    this.voxy$createRenderer();
                }
            });
        }
    }

    @Inject(method = "setLevel", at = @At("HEAD"))
    private void voxy$captureSetWorld(ClientLevel world, CallbackInfo ci) {
        if (this.level != world) {
            this.voxy$shutdownRenderer();
        }
    }

    @Inject(method = "close", at = @At("HEAD"), remap = false)
    private void voxy$injectClose(CallbackInfo ci) {
        this.voxy$shutdownRenderer();
    }

    @Override
    public void voxy$shutdownRenderer() {
        this.voxy$generation++;
        if (this.renderer != null) {
            this.renderer.shutdown();
            this.renderer = null;
        }
    }

    @Override
    public void voxy$rebuildShaderPipeline() {
        if (this.renderer != null) {
            this.renderer.rebuildShaderPipeline();
        }
    }

    @Override
    public void voxy$createRenderer() {
        if (this.renderer != null) return;
        if (!VoxyConfig.CONFIG.enabled) {
            Logger.info("Not creating renderer due to disabled");
            return;
        }
        if (!VoxyConfig.CONFIG.isRenderingEnabled()) {
            Logger.info("Not creating renderer due to disabled rendering");
            return;
        }
        if (this.level == null) {
            Logger.error("Not creating renderer due to null world");
            return;
        }
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            Logger.error("Not creating renderer due to null instance");
            return;
        }
        WorldEngine world;
        try {
            world = WorldIdentifier.ofEngine(this.level);
        } catch (Throwable e) {
            //e.g. the LOD database is held by another Minecraft instance: play on without LODs instead of crashing
            Logger.error("Could not open the LOD world, LODs are off for this world", e);
            return;
        }
        if (world == null) {
            Logger.error("Null world selected");
            return;
        }
        try {
            this.renderer = new VoxyRenderSystem(world, instance.getServiceManager());
        } catch (Throwable e) {
            if (e instanceof OutOfMemoryError) {
                //Not the shader pack's fault: turning shaders off only reloads everything again and runs out of memory
                // a second time on an already full heap
                Logger.error("Voxy renderer creation ran out of memory, LODs are off until the renderer reloads."
                        + " Give the game more memory (-Xmx) or lower the LOD render distance", e);
            } else if (IrisUtil.irisShaderPackEnabled()) {
                Logger.error("Voxy renderer creation failed with a shader pack, disabling shaders", e);
                IrisUtil.disableIrisShaders();
            } else {
                //Errors too (e.g. OutOfMemoryError from a huge atlas): LODs stay off rather than crashing the game
                Logger.error("Voxy renderer creation failed, LODs are off until the renderer reloads", e);
            }
        }
        instance.updateDedicatedThreads();
    }
}
