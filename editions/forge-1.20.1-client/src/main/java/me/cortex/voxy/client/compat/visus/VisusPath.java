package me.cortex.voxy.client.compat.visus;

import dev.visus.api.VisusApi;
import dev.visus.api.gl.GlScope;
import dev.visus.api.lod.DefineSink;
import dev.visus.api.lod.FrameContext;
import dev.visus.api.lod.LodPackException;
import dev.visus.api.lod.LodPipelineListener;
import dev.visus.api.lod.LodProgramProvider;
import dev.visus.api.lod.PackSources;
import dev.visus.api.lod.PipelineView;
import dev.visus.api.lod.UniformContributor;
import dev.visus.api.lod.UniformSink;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.client.iris.IrisShaderPatch;
import me.cortex.voxy.client.iris.IrisVoxyRenderPipelineData;
import me.cortex.voxy.client.iris.ShaderCompatStatus;
import me.cortex.voxy.client.iris.ShaderLoadError;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.ARBDrawBuffersBlend;
import org.lwjgl.opengl.GL30C;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import static org.lwjgl.opengl.GL11C.GL_BLEND;

/**
 * NeoVoxy's way into a shader pack when Visus is installed. This is the only code that touches {@code dev.visus.api}
 * (with its helpers in this package), and it is only loaded when Visus is: every entry point of the rest of NeoVoxy is
 * guarded by {@link IrisUtil#VISUS}.
 *
 * <p>It does what the twelve Oculus mixins in {@code mixin/iris} do on plain Oculus, through the API instead:
 * the provider part adds {@code voxy.json} and friends to the pack's sources and the colour targets, parses the patch
 * and keeps its uniforms alive; the listener part builds the pipeline data once the pack pipeline exists (after its
 * construction, so no reload is ever re-entered from inside a constructor, bug #30), sets up the viewport each frame
 * and releases everything when the pipeline is destroyed; the contributor part adds the {@code VOXY} defines, the
 * {@code vx*} uniforms and the depth samplers.
 */
public final class VisusPath implements LodProgramProvider, LodPipelineListener, UniformContributor {
    /**
     * Pack samplers bind from the same unit as on plain Oculus (BASE_SAMPLER_BINDING_INDEX). No unit is reserved from Visus:
     * a reservation would be taken out of every pack program. It is safe because the binds only happen inside the GL scope
     * of the LOD pass, whose close restores the tracked units and the sampler cache, and Iris rebinds a program's
     * samplers on every program apply.
     */
    private static final int SAMPLER_BASE = 6;
    /** The shader storage bindings NeoVoxy asks Visus for (the pack buffers of voxy.json). */
    private static final int STORAGE_BINDINGS = 8;
    private static final String OWNER = "voxy";
    /** The oldest API revision that has everything called here. Raise it with the first use of something newer. */
    private static final int MIN_REVISION = 1;

    /** What NeoVoxy keeps per pack pipeline. */
    private static final class Entry {
        final PipelineView view;
        final IrisShaderPatch patch;
        IrisVoxyRenderPipelineData data;
        /** The data was built, but the pipeline or the patch failed: NeoVoxy uses its unpatched fallback for this pack. */
        boolean disabled;

        Entry(PipelineView view, IrisShaderPatch patch) {
            this.view = view;
            this.patch = patch;
        }
    }

    private static VisusPath instance;
    private static VisusApi api;
    private static int storageBase = -1;
    private static GlScope scope;
    private static boolean warnedScope;
    private static boolean warnedShaders;

    /** The patches read for each program set (by directory) while the pack loaded. */
    private final Map<String, IrisShaderPatch> patches = new ConcurrentHashMap<>();
    private final Map<PipelineView, Entry> entries = new ConcurrentHashMap<>();
    /** The pipeline that began the latest level render. */
    private static volatile Entry current;
    /** The pipeline the data is being built for (the rebuild of NeoVoxy's pipeline for it is running). */
    private static volatile Entry constructing;
    /** The pipeline whose data the latest NeoVoxy pipeline was built from. */
    private static volatile Entry builtFor;

    private VisusPath() {
    }

    /** Per-buffer blend of voxy.json, through the GL scope of the LOD pass (raw GL if there is none open). */
    static final IrisShaderPatch.IndexedBlend INDEXED_BLEND = new IrisShaderPatch.IndexedBlend() {
        @Override
        public void enable(int buffer) {
            var open = scope;
            if (open != null) {
                open.enableBlendi(buffer);
            } else {
                GL30C.glEnablei(GL_BLEND, buffer);
            }
        }

        @Override
        public void disable(int buffer) {
            var open = scope;
            if (open != null) {
                open.disableBlendi(buffer);
            } else {
                GL30C.glDisablei(GL_BLEND, buffer);
            }
        }

        @Override
        public void funcSeparate(int buffer, int srcRgb, int dstRgb, int srcAlpha, int dstAlpha) {
            var open = scope;
            if (open != null) {
                open.blendFuncSeparatei(buffer, srcRgb, dstRgb, srcAlpha, dstAlpha);
            } else {
                ARBDrawBuffersBlend.glBlendFuncSeparateiARB(buffer, srcRgb, dstRgb, srcAlpha, dstAlpha);
            }
        }
    };

    // ---- registration --------------------------------------------------------------------------------------------

    /** Registers NeoVoxy with Visus. Early (before the first pack loads), once, render thread or client setup. */
    public static synchronized void register() {
        if (instance != null) {
            return;
        }
        VisusApi found = VisusApi.get().orElse(null);
        if (found == null) {
            Logger.error("Visus is installed but has not installed its API; NeoVoxy cannot reach shader packs");
            return;
        }
        if (found.revision() < MIN_REVISION) {
            Logger.error("Visus has API revision " + found.revision() + ", NeoVoxy needs " + MIN_REVISION
                    + " or newer; NeoVoxy cannot reach shader packs. Update Visus");
            return;
        }
        api = found;
        try {
            storageBase = found.lod().samplerUnits().allocateStorageBindings(OWNER, STORAGE_BINDINGS);
        } catch (IllegalStateException e) {
            Logger.error("Visus has no storage buffer bindings left for NeoVoxy; packs with voxy.json buffers use the unpatched fallback", e);
        }
        instance = new VisusPath();
        found.lod().register((LodProgramProvider) instance);
        found.lod().addListener(instance);
        found.lod().register((UniformContributor) instance);
        //Shaders turned off: the last pack's patches (its whole LOD shader sources) go. A pack change needs no clearing
        // here, every program set replaces its own directory's entry, and Visus builds dimension sets after this runs
        found.addReloadListener(packInUse -> {
            if (!packInUse) {
                instance.patches.clear();
            }
        });
        Logger.info("Registered with Visus (API revision " + found.revision() + "), storage bindings from " + storageBase);
    }

    // ---- state queries for the rest of NeoVoxy (IrisUtil) --------------------------------------------------------

    public static boolean packInUse() {
        var visus = api;
        return visus != null && visus.isShaderPackInUse();
    }

    public static boolean packSelected() {
        var visus = api;
        return visus != null && visus.currentPackName().isPresent();
    }

    public static boolean shadowActive() {
        var visus = api;
        return visus != null && visus.isRenderingShadowPass();
    }

    public static boolean separateAo() {
        if (!packInUse()) {
            return false;
        }
        Entry entry = constructing != null ? constructing : current;
        return entry != null && entry.view.separateAo();
    }

    public static void reload() {
        var visus = api;
        if (visus != null && (visus.isShaderPackInUse() || visus.currentPackName().isPresent())) {
            visus.requestReload("NeoVoxy settings changed");
        }
    }

    /** The data of the pipeline NeoVoxy renders for (the one being built, else the one that rendered last). */
    public static IrisVoxyRenderPipelineData currentData() {
        Entry entry = constructing != null ? constructing : current;
        return entry == null || entry.disabled ? null : entry.data;
    }

    /** For {@code RenderPipelineFactory}: the data a new NeoVoxy pipeline is built from; remembers which pipeline that is. */
    public static IrisVoxyRenderPipelineData dataForNewPipeline() {
        Entry entry = constructing != null ? constructing : current;
        builtFor = entry;
        return entry == null || entry.disabled ? null : entry.data;
    }

    /**
     * The NeoVoxy pipeline for the pack pipeline could not be created. Not by turning shaders off (that was #30): NeoVoxy's
     * Iris pipeline is disabled for this pack pipeline alone and LODs fall back to the unpatched post-composite blit.
     */
    public static void pipelineFailed(IrisVoxyRenderPipelineData data, Throwable cause) {
        Entry entry = builtFor;
        if (entry == null || entry.data != data) {
            entry = null;
            if (instance != null) for (Entry candidate : instance.entries.values()) {
                if (candidate.data == data) {
                    entry = candidate;
                    break;
                }
            }
        }
        Logger.error("Failed to create the Voxy render pipeline for the shader pack; LODs use the unpatched fallback for it", cause);
        if (entry != null) {
            disable(entry);
        } else {
            IrisShaderPatch.CURRENT_PACK_HAS_PATCH = false;
        }
    }

    /** Something asked to turn the shader pack off: not done under Visus (no API for it, and no longer needed). */
    public static void keepShadersOn() {
        if (!warnedShaders) {
            warnedShaders = true;
            Logger.warn("Voxy asked to turn shaders off after a failure; with Visus the shader pack stays on and LODs stay off until the renderer or the pack reloads");
        }
    }

    private static void disable(Entry entry) {
        entry.disabled = true;
        entry.data = null;
        activate(entry);
    }

    /** Makes the flags the rest of NeoVoxy reads say what this pipeline has. */
    private static void activate(Entry entry) {
        boolean patched = entry.data != null && !entry.disabled;
        IrisShaderPatch.CURRENT_PACK_HAS_PATCH = patched;
        if (patched) {
            ShaderCompatStatus.setPatched();
        } else if (VoxyConfig.CONFIG.isRenderingEnabled()) {
            if (IrisShaderPatch.impersonateDistantHorizons() && !entry.disabled) {
                ShaderCompatStatus.setDhImpersonation();
            } else {
                ShaderCompatStatus.setUnpatchedFallback();
            }
        }
    }

    // ---- GL scope ------------------------------------------------------------------------------------------------

    /** Opens the GL scope of a LOD pass. False when it could not be opened (one is already open). */
    public static boolean openScope() {
        var visus = api;
        if (visus == null) {
            return false;
        }
        try {
            scope = visus.gl().openScope(OWNER);
            return true;
        } catch (IllegalStateException e) {
            scope = null;
            if (!warnedScope) {
                warnedScope = true;
                Logger.warn("Could not open a Visus GL scope for the LOD pass: " + e.getMessage());
            }
            return false;
        }
    }

    public static void closeScope() {
        var open = scope;
        scope = null;
        if (open != null) {
            open.close();
        }
    }

    // ---- LodProgramProvider --------------------------------------------------------------------------------------

    @Override
    public String id() {
        return OWNER;
    }

    @Override
    public Collection<String> extraSourceNames() {
        return IrisShaderPatch.PATCH_SOURCE_NAMES;
    }

    @Override
    public int extraColorTargets() {
        //colortex16-19, or up to colortex199 with the override: the same as the plain-Oculus mixin
        return System.getProperty("voxy.IrisExtremeColourTexOverride", "false").equalsIgnoreCase("true") ? 184 : 4;
    }

    @Override
    public void onProgramSetBuilt(PackSources sources) throws LodPackException {
        String directory = sources.directory();
        //1.49.0: first, so that nothing below can leave the last pack's patch for this one's pipeline
        this.patches.remove(directory);
        if (!VoxyConfig.CONFIG.isRenderingEnabled()) {
            ShaderCompatStatus.reset();
            IrisShaderPatch.CURRENT_PACK_HAS_PATCH = false;
            return;
        }
        Function<String, String> read = path -> sources.read(path).orElse(null);
        IrisShaderPatch.detectPackPatch(read);
        IrisShaderPatch patch;
        try {
            patch = IrisShaderPatch.makePatch(read);
        } catch (ShaderLoadError e) {
            Logger.error(e);
            //The pack's voxy.json was rejected (parse/version error): Visus keeps loading the pack without NeoVoxy's patch,
            // so the flag that made the pipeline factory wait for a patched pipeline must not stay on
            IrisShaderPatch.CURRENT_PACK_HAS_PATCH = false;
            ShaderCompatStatus.setUnpatchedFallback();
            throw new LodPackException(e.getMessage(), e);
        }
        if (patch == null) {
            return;
        }
        this.patches.put(directory, patch);
        sources.retainUniforms(List.of(patch.getUniformList()));
    }

    // ---- LodPipelineListener -------------------------------------------------------------------------------------

    @Override
    public void onPipelineCreated(PipelineView pipeline) {
        IrisShaderPatch patch = this.patches.get(pipeline.directory());
        Entry entry = new Entry(pipeline, patch);
        if (patch != null) {
            try {
                entry.data = VisusPipelineData.build(pipeline, patch, SAMPLER_BASE, storageBase, STORAGE_BINDINGS);
            } catch (Throwable t) {
                Logger.error("Failed to build the Voxy pipeline data from the shader pack; LODs use the unpatched fallback for it", t);
                entry.disabled = true;
            }
        }
        this.entries.put(pipeline, entry);
        activate(entry);
        //Runs after the pack pipeline is built and installed, so this reload is not re-entered from its constructor (#30)
        rebuild(entry);
    }

    @Override
    public void onBeginLevel(PipelineView pipeline, FrameContext frame) {
        Entry entry = this.entries.get(pipeline);
        if (entry == null) {
            return;
        }
        if (current != entry) {
            current = entry;
            activate(entry);
        }
        var levelRenderer = Minecraft.getInstance().levelRenderer;
        if (levelRenderer == null) {
            return;
        }
        var renderer = ((IGetVoxyRenderSystem) levelRenderer).voxy$getRenderSystem();
        if (renderer == null) {
            return;
        }
        if (builtFor != entry) {
            //NeoVoxy's pipeline was built for another pack pipeline (another dimension's, or before this one existed):
            // build it for this one. Once per change: the factory records the entry it built for, whatever the outcome
            rebuild(entry);
        }
        var captured = IrisUtil.CAPTURED_VIEWPORT_PARAMETERS;
        if (captured != null) {
            captured.apply(renderer);
        }
    }

    @Override
    public void onPipelineDestroyed(PipelineView pipeline) {
        Entry entry = this.entries.remove(pipeline);
        boolean usedByRenderer = entry == null || builtFor == entry || builtFor == null;
        if (usedByRenderer) {
            //1.49.0: only then. Another dimension's pipeline going away took this frame's viewport from the one in use
            IrisUtil.CAPTURED_VIEWPORT_PARAMETERS = null;
            var levelRenderer = Minecraft.getInstance().levelRenderer;
            if (levelRenderer != null) {
                var renderer = ((IGetVoxyRenderSystem) levelRenderer).voxy$getRenderSystem();
                if (renderer != null) {
                    renderer.detachIrisTargets();
                }
            }
        }
        if (entry != null) {
            if (current == entry) {
                current = null;
            }
            if (builtFor == entry) {
                builtFor = null;
            }
            entry.data = null;
        }
    }

    private static void rebuild(Entry entry) {
        var levelRenderer = Minecraft.getInstance().levelRenderer;
        if (levelRenderer == null) {
            return;
        }
        constructing = entry;
        try {
            ((IGetVoxyRenderSystem) levelRenderer).voxy$rebuildShaderPipeline();
        } finally {
            constructing = null;
        }
    }

    // ---- UniformContributor --------------------------------------------------------------------------------------

    @Override
    public void defines(DefineSink sink) {
        if (VoxyConfig.CONFIG.isRenderingEnabled() && IrisUtil.SHADER_SUPPORT) {
            sink.define("VOXY", Integer.toString(IrisShaderPatch.SHADER_DEFINE_VERSION));
            if (IrisShaderPatch.impersonateDistantHorizons()) {
                sink.define("DISTANT_HORIZONS");
            }
        }
    }

    @Override
    public void uniforms(UniformSink sink) {
        if (VoxyConfig.CONFIG.isRenderingEnabled() && IrisUtil.SHADER_SUPPORT) {
            VisusUniforms.add(sink);
            VisusUniforms.addSamplers(sink);
        }
    }
}
