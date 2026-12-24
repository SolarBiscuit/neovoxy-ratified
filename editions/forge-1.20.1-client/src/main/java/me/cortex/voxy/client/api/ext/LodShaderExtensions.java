package me.cortex.voxy.client.api.ext;

import com.mojang.blaze3d.systems.RenderSystem;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.rendering.LodBoundaryFade;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.common.Logger;
import net.minecraft.client.Minecraft;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Registry of {@link LodShaderExtension}s: NeoVoxy's public hook for other mods to shade or move LOD terrain (shared
 * water shading, foliage sway). API version {@value #API_VERSION}; check it with {@link #apiVersion()} before using
 * anything newer. Only active without shader packs: under Oculus the pack's own LOD shaders run instead.
 * <p>
 * API 2 adds, without changing anything from API 1: {@code voxyExt_lightmap(vec2 level)} (the vanilla lightmap at
 * (block, sky) light levels, the lookup the LOD terrain uses), {@code voxyExt_lightLevel(uint light)}, and the
 * {@code VoxyExtFragment} fields {@code lightLevel} and {@code faceShade} ({@link #CAP_LIGHTMAP}).
 * <p>
 * API 4 adds, again without changing anything before it: a fog hook in the LOD composite
 * ({@link LodShaderExtension#glslFog}, {@link LodShaderExtension#fogData}, {@link #CAP_FOG}), the shadow-casting and
 * water top of every column of a built LOD section ({@link LodShaderExtension#sectionColumns},
 * {@link #CAP_SECTION_COLUMNS}), and the texture units reserved for extensions ({@link #EXTENSION_UNIT_FIRST} to
 * {@link #EXTENSION_UNIT_LAST}).
 * <p>
 * API 5 (NeoVoxy 1.45.0) adds, again without changing anything before it: a refresh rate for animating extensions
 * ({@link LodShaderExtension#animationRefreshHz}, {@link #CAP_ANIMATION_RATE}), callbacks after each LOD draw and around
 * the composite ({@link #CAP_PASS_CALLBACKS}), {@link #REQUIRE_SHADES_WATER} for extensions that shade LOD water,
 * the LOD distance ({@link #lodFarDistance()}, {@link #CAP_FAR_DISTANCE}), and units 8-15 for extensions (14 and 15
 * were already free).
 * <p>
 * API 6 (NeoVoxy 1.47.2) adds, again without changing anything before it: {@link #requestSectionRemesh}, which makes
 * every loaded LOD section mesh (and so report its columns and emitters) again without tearing the renderer down.
 * <p>
 * API 7 (NeoVoxy 1.49.0) adds, again without changing anything before it: {@link #requestSectionReport}, the same reports
 * without a mesh ({@link #CAP_SECTION_REPORT}); {@link LodShaderExtension#onWorldClosed} ({@link #CAP_WORLD_CLOSED}); and fog
 * given as transmittance and scattered light ({@link LodShaderExtension#glslFogSplit}, {@link #CAP_FOG_SPLIT}).
 * <p>
 * Failure isolation (1.45.1): every call into an extension is guarded. An extension that throws is logged once per
 * method and disabled after {@value #MAX_FAILURES} failures; one whose LOD shader code does not compile on its own is
 * disabled alone; the others keep running. {@code /voxy debug ext} lists disabled extensions with the reason.
 * <p>
 * Build-time answers ({@link LodShaderExtension#glslCommon}, {@code glslVertex}, {@code glslFragment},
 * {@code glslFog}, {@code glslFogSplit}, {@link LodShaderExtension#requires} and {@link LodShaderExtension#targetApi}) are read once per
 * renderer or shader build (and after {@link #requestShaderRebuild} / {@link #requestRendererRebuild}), not per frame.
 * {@link LodShaderExtension#animating} and {@link LodShaderExtension#animationRefreshHz} stay live.
 * <p>
 * Threads (1.45.3): the build-time answers are only ever read on the render thread, as in 1.45.0 and before. The mesh
 * and model bake threads use the answers the render thread last read and never call those methods. (1.45.1 and
 * 1.45.2 could read them on the model bake thread. AtmospheraLib's {@code glslCommon} reads GL state, and LWJGL aborts
 * the whole process for a GL call on a thread without a context: the game closed with no crash report on join.)
 */
public final class LodShaderExtensions {
    public static final int API_VERSION = 7;

    /** The translucent pass gets {@code f.sceneDepth}: linear depth of the opaque LOD terrain behind the fragment. */
    public static final int REQUIRE_OPAQUE_DEPTH = 1;
    /** Plant, aquatic and leaf-cube quads with a non-zero material word are never merged at LOD 0 (vertex offsets). */
    public static final int REQUIRE_UNMERGED_FOLIAGE = 2;

    public static final int CAP_VERTEX = 1;
    public static final int CAP_FRAGMENT = 2;
    public static final int CAP_MATERIAL = 4;
    public static final int CAP_ANCHOR = 8;
    public static final int CAP_OPAQUE_DEPTH = 16;
    public static final int CAP_DUAL_SOURCE = 32;
    public static final int CAP_UNMERGED_FOLIAGE = 64;
    /** API 2: {@code voxyExt_lightmap}, {@code f.lightLevel} and {@code f.faceShade} (light = lightmap times face shade). */
    public static final int CAP_LIGHTMAP = 128;
    /** API 3: {@link LodShaderExtension#emitterWordFor} and {@link LodShaderExtension#sectionEmitters}. */
    public static final int CAP_SECTION_EMITTERS = 256;
    /** API 3: report emitter voxels per built LOD section ({@link LodShaderExtension#sectionEmitters}). */
    public static final int REQUIRE_SECTION_EMITTERS = 4;
    /** Most emitter voxels reported for one section. */
    public static final int MAX_SECTION_EMITTERS = 1024;
    /** API 4: the LOD composite runs {@link LodShaderExtension#glslFog} (no requirement flag needed). */
    public static final int CAP_FOG = 512;
    /** API 4: {@link LodShaderExtension#sectionColumns}. */
    public static final int CAP_SECTION_COLUMNS = 1024;
    /** API 4: report the shadow-casting and water top of each column per built LOD section. */
    public static final int REQUIRE_SECTION_COLUMNS = 16;
    /** API 5: {@link LodShaderExtension#animationRefreshHz} is honoured. */
    public static final int CAP_ANIMATION_RATE = 2048;
    /** API 5: {@link LodShaderExtension#afterLodDraw}, {@link LodShaderExtension#beforeComposite} and afterComposite. */
    public static final int CAP_PASS_CALLBACKS = 4096;
    /** API 5: {@link #REQUIRE_SHADES_WATER} is honoured. */
    public static final int CAP_SHADES_WATER = 8192;
    /** API 5: {@link #lodFarDistance()}. */
    public static final int CAP_FAR_DISTANCE = 16384;
    /**
     * API 5: this extension's fragment code runs on LOD water (it changes water colour or transparency, also as a side
     * effect of a tint applied to every pass). With the "Water hand-over with extensions" option, NeoVoxy then leaves
     * the near-water band to vanilla water. API 4 extensions are judged by having fragment statements at all.
     */
    public static final int REQUIRE_SHADES_WATER = 32;
    /**
     * Texture units NeoVoxy never binds during LOD terrain draws or its composite, for extensions to bind in
     * {@link LodShaderExtension#beforeLodDraw} (NeoVoxy uses 0-7 there). API 4 documented 8-13; API 5 documents 8-15.
     * NeoVoxy unbinds 0-15 (every texture target and the sampler) after its LOD frame; bind yours before every draw.
     */
    public static final int EXTENSION_UNIT_FIRST = 8;
    public static final int EXTENSION_UNIT_LAST = 15;

    /**
     * Material word bits NeoVoxy itself reads: {@link #MATERIAL_UNMERGED} keeps the model's non-opaque quads one voxel
     * each at LOD 0 (needs {@link #REQUIRE_UNMERGED_FOLIAGE}-style per-vertex offsets to be crack free), and the two
     * bits at {@link #MATERIAL_ANCHOR_SHIFT} ask for a column anchor (1 bottom, 2 top), handed to the shader as
     * {@code voxyExt_anchor(quadFlags)}. Bits 0-7 and 11-31 are the extensions' own.
     */
    public static final int MATERIAL_ANCHOR_SHIFT = 8;
    public static final int MATERIAL_UNMERGED = 1 << 10;

    /** Largest vertex offset (blocks) the shader applies; section culling boxes already allow a full voxel. */
    public static final float MAX_VERTEX_OFFSET = 0.25f;

    /** Throws from one extension before NeoVoxy stops calling it (logged once per method). */
    public static final int MAX_FAILURES = 3;

    /** One registered extension and its failure state. */
    private static final class Entry {
        final LodShaderExtension extension;
        final String id;
        final AtomicInteger failures = new AtomicInteger();
        final Set<String> logged = ConcurrentHashMap.newKeySet();
        volatile String disabledReason;
        //Render thread: the targetApi()/API 5 mismatch warning was given (on the first snapshot build that saw it)
        boolean warned;
        //Render thread: beforeLodDraw threw in the current pass, so its afterLodDraw is skipped
        boolean beforeFailed;

        Entry(LodShaderExtension extension, String id) {
            this.extension = extension;
            this.id = id;
        }

        boolean disabled() {
            return this.disabledReason != null;
        }
    }

    /** The build-time answers of the enabled extensions, read once per build. Immutable. */
    private static final class Snapshot {
        static final Snapshot EMPTY = new Snapshot(new Entry[0], new String[0], new String[0], new String[0],
                new String[0], new boolean[0], new int[0], new int[0]);

        final Entry[] entries;
        final String[] common, vertex, fragment, fog;
        /** Per extension: {@link #fog} is its glslFogSplit (API 7), not its glslFog. */
        final boolean[] fogSplit;
        final int[] requires, targetApi;
        final int requiresAny;
        final boolean anyStatements, anyFragment, anyFog, anyShadesWater;

        Snapshot(Entry[] entries, String[] common, String[] vertex, String[] fragment, String[] fog, boolean[] fogSplit,
                 int[] requires, int[] targetApi) {
            this.entries = entries;
            this.common = common;
            this.vertex = vertex;
            this.fragment = fragment;
            this.fog = fog;
            this.fogSplit = fogSplit;
            this.requires = requires;
            this.targetApi = targetApi;
            int any = 0;
            boolean statements = false, frag = false, fogAny = false, water = false;
            for (int i = 0; i < entries.length; i++) {
                any |= requires[i];
                boolean hasFrag = !fragment[i].isBlank();
                statements |= hasFrag || !vertex[i].isBlank();
                frag |= hasFrag;
                fogAny |= !fog[i].isBlank();
                water |= targetApi[i] >= 5 ? (requires[i] & REQUIRE_SHADES_WATER) != 0 : hasFrag;
            }
            this.requiresAny = any;
            this.anyStatements = statements;
            this.anyFragment = frag;
            this.anyFog = fogAny;
            this.anyShadesWater = water;
        }

        int indexOf(Entry entry) {
            for (int i = 0; i < this.entries.length; i++) {
                if (this.entries[i] == entry) return i;
            }
            return -1;
        }
    }

    private static final List<Entry> ENTRIES = new CopyOnWriteArrayList<>();
    //Last answers the render thread read; never null. Workers read it as is and never rebuild it
    private static volatile Snapshot snapshot = Snapshot.EMPTY;
    //Set by any thread when the answers may have changed; the render thread rebuilds on its next use
    private static volatile boolean dirty = true;
    //Render thread, during a compile test: only this extension is in the snapshot
    private static volatile Entry isolated;
    //Set when the extension code failed to compile; cleared by the next rebuild request
    private static volatile String compileFailure;
    //Set when the extension fog code failed to compile in the composite; cleared by the next rebuild request
    private static volatile String fogCompileFailure;

    private LodShaderExtensions() {
    }

    public static int apiVersion() {
        return API_VERSION;
    }

    /** API 7: {@link #requestSectionReport}. */
    public static final int CAP_SECTION_REPORT = 32768;
    /** API 7: {@link LodShaderExtension#onWorldClosed}. */
    public static final int CAP_WORLD_CLOSED = 65536;
    /** API 7: {@link LodShaderExtension#glslFogSplit}. */
    public static final int CAP_FOG_SPLIT = 131072;

    /** Everything this NeoVoxy build supports ({@code CAP_*}). */
    public static int capabilities() {
        return CAP_VERTEX | CAP_FRAGMENT | CAP_MATERIAL | CAP_ANCHOR | CAP_OPAQUE_DEPTH | CAP_DUAL_SOURCE | CAP_UNMERGED_FOLIAGE
                | CAP_LIGHTMAP | CAP_SECTION_EMITTERS | CAP_FOG | CAP_SECTION_COLUMNS
                | CAP_ANIMATION_RATE | CAP_PASS_CALLBACKS | CAP_SHADES_WATER | CAP_FAR_DISTANCE
                | CAP_SECTION_REPORT | CAP_WORLD_CLOSED | CAP_FOG_SPLIT;
    }

    /**
     * API 5: how far LOD terrain reaches from the camera, in blocks (the LOD render distance option). Any thread; 0
     * while NeoVoxy renders nothing (rendering off, no LOD renderer, or LOD rendering stopped after an error).
     */
    public static float lodFarDistance() {
        if (!VoxyConfig.CONFIG.isRenderingEnabled()) {
            return 0f;
        }
        var system = IGetVoxyRenderSystem.getNullable();
        if (system == null || system.isRenderFailed()) {
            return 0f;
        }
        return VoxyConfig.CONFIG.getLodRenderDistanceBlocks();
    }

    /**
     * Adds an extension. Register during mod construction or client setup (any thread); registering later rebuilds the
     * active LOD renderer (and its models) on the render thread.
     */
    public static void register(LodShaderExtension extension) {
        String id = extension.id();
        synchronized (LodShaderExtensions.class) {
            for (Entry existing : ENTRIES) {
                if (existing.id.equals(id)) {
                    throw new IllegalArgumentException("Duplicate LOD shader extension " + id);
                }
            }
            ENTRIES.add(new Entry(extension, id));
            dirty = true;
        }
        Logger.info("LOD shader extension registered: " + id);
        if (Minecraft.getInstance().level != null) {
            requestRendererRebuild("LOD shader extension " + id + " registered");
        }
    }

    /**
     * API 5 and 7 answers given by an extension that does not declare that {@code targetApi()} are ignored: say so once.
     * Render thread (from the snapshot build), since it reads build-time answers.
     */
    private static void warnApiMismatch(LodShaderExtension extension, String id) {
        try {
            if (extension.targetApi() < 7 && !nonNull(extension.glslFogSplit()).isBlank()) {
                Logger.warn("LOD shader extension " + id + " has glslFogSplit code but targetApi() is "
                        + extension.targetApi() + "; NeoVoxy uses its glslFog until targetApi() returns 7");
            }
            if (extension.targetApi() >= 5) {
                return;
            }
            if ((extension.requires() & REQUIRE_SHADES_WATER) != 0) {
                Logger.warn("LOD shader extension " + id + " declares REQUIRE_SHADES_WATER but targetApi() is "
                        + extension.targetApi() + "; NeoVoxy ignores it until targetApi() returns 5");
            }
            if (extension.animationRefreshHz() > 0) {
                Logger.warn("LOD shader extension " + id + " asks for animationRefreshHz " + extension.animationRefreshHz()
                        + " but targetApi() is " + extension.targetApi() + "; NeoVoxy redraws every frame until targetApi() returns 5");
            }
        } catch (Throwable ignored) {
            //Reported by the guarded calls later
        }
    }

    public static List<LodShaderExtension> registered() {
        List<LodShaderExtension> out = new ArrayList<>(ENTRIES.size());
        for (Entry entry : ENTRIES) out.add(entry.extension);
        return List.copyOf(out);
    }

    /** Registered, option on, no shader pack (the build-time switch, regardless of compile results). */
    private static boolean available() {
        return !ENTRIES.isEmpty() && VoxyConfig.CONFIG.lodShaderExtensions && !IrisUtil.irisShaderPackEnabled();
    }

    /** True when registered extensions are compiled into the LOD shaders (option on, no shader pack). */
    public static boolean active() {
        return available() && compileFailure == null && snapshot().entries.length != 0;
    }

    /**
     * Some extension adds vertex or fragment statements. Without any, the LOD shaders are built without extension code
     * (no common code, no {@code VOXY_EXT_*} defines): see {@link #glsl()} for the AMD driver crash this avoids.
     */
    public static boolean hasStatements() {
        return snapshot().anyStatements;
    }

    /** Some extension adds fragment statements. */
    public static boolean hasFragment() {
        return snapshot().anyFragment;
    }

    /**
     * The LOD terrain shaders did not compile with the extension code: NeoVoxy rebuilt them without it and keeps the
     * extensions off until {@link #requestRendererRebuild} or a restart.
     */
    public static void reportCompileFailure(Throwable error) {
        compileFailure = String.valueOf(error.getMessage());
        Logger.error("LOD shader extensions failed to compile together; LODs render without them (" + describeIds() + ")", error);
    }

    /** The composite did not compile with the extensions' fog code: NeoVoxy built it without and keeps that off. */
    public static void reportFogCompileFailure(Throwable error) {
        fogCompileFailure = String.valueOf(error.getMessage());
        Logger.error("LOD shader extension fog code failed to compile; the LOD composite runs without it (" + describeIds() + ")", error);
    }

    // ---- compile isolation (render thread, while building shaders) ---------------------------------------------------

    /** Ids of the enabled extensions with vertex or fragment statements, in registration order. */
    public static List<String> statementIds() {
        Snapshot s = snapshot();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < s.entries.length; i++) {
            if (!s.vertex[i].isBlank() || !s.fragment[i].isBlank()) out.add(s.entries[i].id);
        }
        return out;
    }

    /** Ids of the enabled extensions with fog statements, in registration order. */
    public static List<String> fogIds() {
        Snapshot s = snapshot();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < s.entries.length; i++) {
            if (!s.fog[i].isBlank()) out.add(s.entries[i].id);
        }
        return out;
    }

    /**
     * Render thread, shader build only: while set, {@link #glsl()}, {@link #fogGlsl()} and the defines see only this
     * extension, so its code can be compiled on its own. {@code null} restores all enabled extensions.
     */
    public static void isolateForCompile(String id) {
        if (id == null) {
            isolated = null;
            return;
        }
        for (Entry entry : ENTRIES) {
            if (entry.id.equals(id)) {
                isolated = entry;
                return;
            }
        }
        isolated = null;
    }

    /** Disables one extension for the session (its code and callbacks), for example because it does not compile alone. */
    public static void disable(String id, String reason, Throwable error) {
        for (Entry entry : ENTRIES) {
            if (entry.id.equals(id)) {
                disable(entry, reason, error, false);
                return;
            }
        }
    }

    private static void disable(Entry entry, String reason, Throwable error, boolean rebuildShaders) {
        boolean hadCode;
        synchronized (LodShaderExtensions.class) {
            if (entry.disabled()) {
                return;
            }
            Snapshot s = snapshot;
            int index = s == null ? -1 : s.indexOf(entry);
            hadCode = index >= 0 && (!s.common[index].isBlank() || !s.vertex[index].isBlank()
                    || !s.fragment[index].isBlank() || !s.fog[index].isBlank());
            entry.disabledReason = reason;
            dirty = true;
        }
        String message = "LOD shader extension " + entry.id + " disabled: " + reason + " (other extensions keep running)";
        if (error != null) {
            Logger.error(message, error);
        } else {
            Logger.error(message);
        }
        if (rebuildShaders && hadCode) {
            requestShaderRebuild("LOD shader extension " + entry.id + " disabled");
        }
    }

    private static String describeIds() {
        StringBuilder out = new StringBuilder();
        for (Entry entry : ENTRIES) {
            if (entry.disabled()) continue;
            if (out.length() != 0) out.append(", ");
            out.append(entry.id);
        }
        return out.toString();
    }

    /**
     * Rebuilds the LOD renderer (shaders, models, meshes) on the render thread, for example after an extension's
     * {@link LodShaderExtension#materialBitsFor} answers changed.
     */
    public static void requestRendererRebuild(String reason) {
        compileFailure = null;
        fogCompileFailure = null;
        dirty = true;
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.level == null || !((Object) minecraft.levelRenderer instanceof IGetVoxyRenderSystem holder)) {
                return;
            }
            if (!VoxyConfig.CONFIG.isRenderingEnabled() || holder.voxy$getRenderSystem() == null) {
                return;
            }
            Logger.info("Rebuilding the LOD renderer: " + reason);
            forgetEmitterWords();
            holder.voxy$shutdownRenderer();
            holder.voxy$createRenderer();
        });
    }

    /**
     * API 6 (1.47.2): meshes every loaded LOD section again in place, for an extension that turned on
     * {@link #REQUIRE_SECTION_COLUMNS} or {@link #REQUIRE_SECTION_EMITTERS} after those sections were built (so they never
     * reported). The extensions' build-time answers are read again first, so the mesh threads see the new flags; the
     * renderer, its GPU geometry, shaders and baked models stay, and the old meshes are drawn until the new ones land.
     * {@link #requestRendererRebuild} throws all of that away, and the mesh and ingest threads still offering work to
     * the old renderer while it shuts down race it. Shader code is not recompiled and models are not baked again: use
     * {@link #requestShaderRebuild} or {@link #requestRendererRebuild} when GLSL, a pipeline flag or
     * {@link LodShaderExtension#materialBitsFor} answers changed. Deferred to the render thread's next task run; does
     * nothing without a level or a renderer (the next renderer reads the flags when it is built).
     */
    public static void requestSectionRemesh(String reason) {
        dirty = true;
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.level == null || !VoxyConfig.CONFIG.isRenderingEnabled()) {
                return;
            }
            var renderSystem = IGetVoxyRenderSystem.getNullable();
            if (renderSystem == null) {
                return;
            }
            snapshot();//Publish the new flags before any section is queued
            forgetEmitterWords();
            int count = renderSystem.debugRemeshAll();
            Logger.info("Remeshing " + count + " LOD sections in place: " + reason);
        });
    }

    /**
     * API 7 (1.49.0, {@link #CAP_SECTION_REPORT}): every loaded LOD section reports its columns and emitters again
     * ({@link LodShaderExtension#sectionColumns}, {@link LodShaderExtension#sectionEmitters}) without being meshed. For an
     * extension that turned on {@link #REQUIRE_SECTION_COLUMNS} or {@link #REQUIRE_SECTION_EMITTERS} after the sections
     * were built, or whose {@link LodShaderExtension#emitterWordFor} answers changed: the flags and the words are read
     * again first, as in {@link #requestSectionRemesh}, which does the same but builds every mesh too. Reports come from
     * the mesh worker threads over the next seconds, a few at a time so that waiting meshes go on; a second request while
     * one runs adds only the sections already reported. Deferred to the render thread's next task run; does nothing
     * without a level or a renderer, or when no extension wants reports.
     */
    public static void requestSectionReport(String reason) {
        dirty = true;
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.level == null || !VoxyConfig.CONFIG.isRenderingEnabled()) {
                return;
            }
            var renderSystem = IGetVoxyRenderSystem.getNullable();
            if (renderSystem == null) {
                return;
            }
            snapshot();//Publish the new flags before any section is queued
            if (!wantsSectionColumns() && !wantsSectionEmitters()) {
                return;
            }
            forgetEmitterWords();
            int count = renderSystem.reportAllSections();
            Logger.info("Reporting " + count + " LOD sections again: " + reason);
        });
    }

    /**
     * Recompiles only the LOD shaders (no model or mesh rebuild), for example after the GLSL an extension returns
     * changed because one of its features was switched on or off. Render thread, deferred to the next task run.
     */
    public static void requestShaderRebuild(String reason) {
        compileFailure = null;
        fogCompileFailure = null;
        dirty = true;
        Minecraft minecraft = Minecraft.getInstance();
        minecraft.execute(() -> {
            if (minecraft.level == null || !((Object) minecraft.levelRenderer instanceof IGetVoxyRenderSystem holder)) {
                return;
            }
            if (holder.voxy$getRenderSystem() == null) {
                return;
            }
            Logger.info("Recompiling the LOD shaders: " + reason);
            holder.voxy$rebuildShaderPipeline();
        });
    }

    /**
     * Render thread, when NeoVoxy starts building its LOD renderer or pipeline: the extensions' build-time answers are
     * read again, right away, so the mesh and model bake threads started after this see them.
     */
    public static void beginBuild() {
        dirty = true;
        if (RenderSystem.isOnRenderThread()) {
            snapshot();
        }
    }

    /**
     * The extensions' build-time answers. Only the render thread reads them from the extensions (rebuilding when they
     * may have changed); any other thread gets the last published answers and never calls an extension's getters
     * (1.45.3, see the class comment: a GL call off the render thread aborts the process).
     */
    private static Snapshot snapshot() {
        if (!RenderSystem.isOnRenderThread()) {
            return snapshot;
        }
        Entry only = isolated;
        if (only != null) {
            return buildSnapshot(List.of(only));
        }
        if (dirty) {
            synchronized (LodShaderExtensions.class) {
                if (dirty) {
                    //Cleared before the build: an invalidation while it runs marks it dirty again
                    dirty = false;
                    snapshot = ENTRIES.isEmpty() ? Snapshot.EMPTY : buildSnapshot(ENTRIES);
                }
            }
        }
        return snapshot;
    }

    private static Snapshot buildSnapshot(List<Entry> source) {
        List<Entry> entries = new ArrayList<>(source.size());
        List<String[]> texts = new ArrayList<>(source.size());
        List<int[]> ints = new ArrayList<>(source.size());
        for (Entry entry : source) {
            if (entry.disabled()) continue;
            LodShaderExtension extension = entry.extension;
            if (!entry.warned) {
                entry.warned = true;
                warnApiMismatch(extension, entry.id);
            }
            try {
                int targetApi = extension.targetApi();
                String split = splitFog(extension, targetApi);
                boolean useSplit = !split.isBlank();
                String[] t = {nonNull(extension.glslCommon()), nonNull(extension.glslVertex()),
                        nonNull(extension.glslFragment()), useSplit ? split : nonNull(extension.glslFog())};
                int[] n = {extension.requires(), targetApi, useSplit ? 1 : 0};
                entries.add(entry);
                texts.add(t);
                ints.add(n);
            } catch (Throwable t) {
                //Not under the class lock's snapshot field: mark it directly, the caller is building the snapshot
                if (entry.disabledReason == null) {
                    entry.disabledReason = "it threw while NeoVoxy read its shader code or flags";
                    Logger.error("LOD shader extension " + entry.id + " disabled: " + entry.disabledReason
                            + " (other extensions keep running)", t);
                }
            }
        }
        int n = entries.size();
        String[] common = new String[n], vertex = new String[n], fragment = new String[n], fog = new String[n];
        boolean[] fogSplit = new boolean[n];
        int[] requires = new int[n], targetApi = new int[n];
        for (int i = 0; i < n; i++) {
            String[] t = texts.get(i);
            common[i] = t[0];
            vertex[i] = t[1];
            fragment[i] = t[2];
            fog[i] = t[3];
            requires[i] = ints.get(i)[0];
            targetApi[i] = ints.get(i)[1];
            fogSplit[i] = ints.get(i)[2] != 0;
        }
        return new Snapshot(entries.toArray(new Entry[0]), common, vertex, fragment, fog, fogSplit, requires, targetApi);
    }

    /** API 7: the extension's glslFogSplit, or "" when its glslFog is to be used. */
    static String splitFog(LodShaderExtension extension, int targetApi) {
        return targetApi >= 7 ? nonNull(extension.glslFogSplit()) : "";
    }

    private static String nonNull(String s) {
        return s == null ? "" : s;
    }

    // ---- boundary data for extensions -----------------------------------------------------------------------------

    /** Camera distance (blocks) where LOD pixels start replacing vanilla terrain, or the vanilla edge when off. */
    public static float boundaryFadeStart() {
        var fade = LodBoundaryFade.getDistances();
        return fade.enabled() ? fade.fadeStart() : vanillaRenderDistanceBlocks();
    }

    /** Camera distance (blocks) past which only LODs draw, or the vanilla edge when the transition is off. */
    public static float boundaryFadeEnd() {
        var fade = LodBoundaryFade.getDistances();
        return fade.enabled() ? fade.fadeEnd() : vanillaRenderDistanceBlocks();
    }

    public static float vanillaRenderDistanceBlocks() {
        return Minecraft.getInstance().options.getEffectiveRenderDistance() * 16.0f;
    }

    // ---- NeoVoxy internals ----------------------------------------------------------------------------------------

    /** Per extension: its emitter word per block id of one world's mapper (0 unknown, else word << 1 | 1). */
    private static final class EmitterTable {
        final me.cortex.voxy.common.world.other.Mapper mapper;
        volatile int[] words = new int[0];

        EmitterTable(me.cortex.voxy.common.world.other.Mapper mapper) {
            this.mapper = mapper;
        }

        int word(Entry entry, int blockId) {
            int[] w = this.words;
            if (blockId < w.length && w[blockId] != 0) {
                return w[blockId] >>> 1;
            }
            int word;
            try {
                word = entry.extension.emitterWordFor(this.mapper.getBlockStateFromBlockId(blockId)) & 0x7FFFFFFF;
            } catch (Throwable t) {
                fail(entry, "emitterWordFor", t);
                word = 0;
            }
            synchronized (this) {
                w = this.words;
                if (blockId >= w.length) {
                    w = java.util.Arrays.copyOf(w, Math.max(blockId + 1, w.length * 2 + 64));
                }
                w[blockId] = word << 1 | 1;
                this.words = w;
            }
            return word;
        }
    }

    private static final java.util.Map<Entry, EmitterTable> EMITTER_TABLES = new ConcurrentHashMap<>();

    /**
     * 1.47.3: the emitter words are asked again from the next section built. They were kept for the whole world, so a
     * word an extension gave before it knew the block (Lumis answers neutral until the render thread has coloured a
     * state) stayed in every later report, and the rebuild that extension asked for to correct it changed nothing.
     * A mesh thread still holding the old table finishes its section with it; that section is queued again by the
     * remesh, report or rebuild that called this.
     */
    static void forgetEmitterWords() {
        EMITTER_TABLES.clear();
        columnTable = null;//1.47.4: the column kinds too (both hold the world's Mapper)
    }

    /**
     * 1.47.4: world left (ClientSessionEvents.sessionEnd). The emitter and column tables held the old world's
     * {@code Mapper}, and through it its block states and biomes, until the next world's first report replaced them.
     */
    public static void onSessionEnd() {
        forgetEmitterWords();
        //API 7. The renderer is gone (it waits for its mesh and report jobs), so this comes after the last report
        for (Entry entry : ENTRIES) {
            if (entry.disabled()) continue;
            try {
                entry.extension.onWorldClosed();
            } catch (Throwable t) {
                fail(entry, "onWorldClosed", t);
            }
        }
    }

    /** Mesh build and report threads: gives a section to every extension that asked for its emitters or columns. */
    public static void reportSection(me.cortex.voxy.common.world.other.Mapper mapper, me.cortex.voxy.common.world.WorldSection section) {
        if (wantsSectionEmitters()) {
            reportSectionEmitters(mapper, section.lvl, section.x, section.y, section.z, section._unsafeGetRawDataArray());
        }
        if (wantsSectionColumns()) {
            reportSectionColumns(mapper, section.lvl, section.x, section.y, section.z, section._unsafeGetRawDataArray());
        }
    }

    private static final ThreadLocal<long[]> EMITTER_BUFFER = ThreadLocal.withInitial(() -> new long[MAX_SECTION_EMITTERS]);

    /** Some extension wants {@link LodShaderExtension#sectionEmitters} (mesh build threads). */
    public static boolean wantsSectionEmitters() {
        if (ENTRIES.isEmpty() || !VoxyConfig.CONFIG.lodShaderExtensions) {
            return false;
        }
        return (snapshot().requiresAny & REQUIRE_SECTION_EMITTERS) != 0;
    }

    /**
     * Mesh build thread: scans a section's voxels for each extension that asked for emitters and reports them. About
     * one table read per non-air voxel; air is skipped by its id.
     */
    public static void reportSectionEmitters(me.cortex.voxy.common.world.other.Mapper mapper, int lodLevel,
                                             int sectionX, int sectionY, int sectionZ, long[] data) {
        Snapshot s = snapshot();
        for (int e = 0; e < s.entries.length; e++) {
            Entry entry = s.entries[e];
            if ((s.requires[e] & REQUIRE_SECTION_EMITTERS) == 0 || entry.disabled()) {
                continue;
            }
            EmitterTable table = EMITTER_TABLES.get(entry);
            if (table == null || table.mapper != mapper) {
                table = new EmitterTable(mapper);
                EMITTER_TABLES.put(entry, table);
            }
            long[] out = EMITTER_BUFFER.get();
            int n = 0;
            for (int i = 0; i < data.length && n < out.length; i++) {
                long id = data[i];
                if (me.cortex.voxy.common.world.other.Mapper.isAir(id)) {
                    continue;
                }
                int word = table.word(entry, me.cortex.voxy.common.world.other.Mapper.getBlockId(id));
                if (word != 0) {
                    out[n++] = (long) word << 15 | i;
                }
            }
            try {
                entry.extension.sectionEmitters(lodLevel, sectionX, sectionY, sectionZ, out, n);
            } catch (Throwable t) {
                fail(entry, "sectionEmitters", t);
            }
        }
    }

    // ---- API 4: section columns -------------------------------------------------------------------------------

    /** Per world mapper: per block id, 0 unknown, 1 neither, 2 casts a shadow, 3 water, 4 casts and is water. */
    private static final class ColumnTable {
        final me.cortex.voxy.common.world.other.Mapper mapper;
        volatile byte[] kinds = new byte[0];

        ColumnTable(me.cortex.voxy.common.world.other.Mapper mapper) {
            this.mapper = mapper;
        }

        int kind(int blockId) {
            byte[] k = this.kinds;
            if (blockId < k.length && k[blockId] != 0) {
                return k[blockId];
            }
            int kind = 1;
            try {
                BlockState state = this.mapper.getBlockStateFromBlockId(blockId);
                boolean water = state.getFluidState().is(net.minecraft.tags.FluidTags.WATER);
                boolean caster = !state.isAir() && (state.canOcclude()
                        || state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock
                        || state.getFluidState().isEmpty() && this.mapper.getBlockStateOpacity(blockId) > 0);
                kind = caster ? (water ? 4 : 2) : (water ? 3 : 1);
            } catch (Throwable t) {
                kind = 1;
            }
            synchronized (this) {
                k = this.kinds;
                if (blockId >= k.length) {
                    k = java.util.Arrays.copyOf(k, Math.max(blockId + 1, k.length * 2 + 64));
                }
                k[blockId] = (byte) kind;
                this.kinds = k;
            }
            return kind;
        }
    }

    private static volatile ColumnTable columnTable;
    private static final ThreadLocal<short[][]> COLUMN_BUFFERS = ThreadLocal.withInitial(() -> new short[][]{new short[1024], new short[1024]});

    /** Some extension wants {@link LodShaderExtension#sectionColumns} (mesh build threads). */
    public static boolean wantsSectionColumns() {
        if (ENTRIES.isEmpty() || !VoxyConfig.CONFIG.lodShaderExtensions) {
            return false;
        }
        return (snapshot().requiresAny & REQUIRE_SECTION_COLUMNS) != 0;
    }

    /**
     * Mesh build thread: the highest shadow-casting and water voxel of every column of a section, reported to every
     * extension that asked. One table read per non-air voxel from the top of each column down, stopping when both are
     * found.
     */
    public static void reportSectionColumns(me.cortex.voxy.common.world.other.Mapper mapper, int lodLevel,
                                            int sectionX, int sectionY, int sectionZ, long[] data) {
        ColumnTable table = columnTable;
        if (table == null || table.mapper != mapper) {
            table = new ColumnTable(mapper);
            columnTable = table;
        }
        short[][] buffers = COLUMN_BUFFERS.get();
        short[] top = buffers[0];
        short[] water = buffers[1];
        for (int column = 0; column < 1024; column++) {
            int t = -1;
            int w = -1;
            for (int y = 31; y >= 0 && (t < 0 || w < 0); y--) {
                long id = data[y << 10 | column];
                if (me.cortex.voxy.common.world.other.Mapper.isAir(id)) {
                    continue;
                }
                int kind = table.kind(me.cortex.voxy.common.world.other.Mapper.getBlockId(id));
                if (t < 0 && (kind == 2 || kind == 4)) {
                    t = y;
                }
                if (w < 0 && (kind == 3 || kind == 4)) {
                    w = y;
                }
                if (t >= 0 && w < 0) {
                    break;   // water under a caster is not the water top this column shows
                }
            }
            top[column] = (short) t;
            water[column] = (short) w;
        }
        Snapshot s = snapshot();
        for (int e = 0; e < s.entries.length; e++) {
            Entry entry = s.entries[e];
            if ((s.requires[e] & REQUIRE_SECTION_COLUMNS) == 0 || entry.disabled()) {
                continue;
            }
            try {
                entry.extension.sectionColumns(lodLevel, sectionX, sectionY, sectionZ, top, water);
            } catch (Throwable t) {
                fail(entry, "sectionColumns", t);
            }
        }
    }

    // ---- API 4: fog --------------------------------------------------------------------------------------------

    private static final float[] FOG_DATA = new float[32];

    /**
     * Some extension has fog statements (the composite shaders are built with them). Independent of the terrain shader
     * compile result: the fog hook lives in the composite.
     */
    public static boolean hasFog() {
        return available() && fogCompileFailure == null && snapshot().anyFog;
    }

    /** The extensions' fog for the LOD composite shaders (replaces {@code //@VOXY_EXT_FOG}), or "". */
    public static String fogGlsl() {
        if (!hasFog()) {
            return "";
        }
        Snapshot s = snapshot();
        String[] ids = new String[s.entries.length];
        for (int i = 0; i < ids.length; i++) ids[i] = s.entries[i].id;
        return fogCode(ids, s.fog, s.fogSplit);
    }

    /**
     * 1.49.0: one function per extension with fog ({@code voxyExt_fog<i>}), then {@code voxyExt_fogAll}, which runs them in
     * registration order on NeoVoxy's premultiplied colour. API 7 parts are applied as they are. {@code glslFog} works on
     * a plain colour, so on a see-through pixel it also runs on black, which gives its scattered light alone (1.48.0, H4).
     */
    static String fogCode(String[] ids, String[] fog, boolean[] split) {
        StringBuilder out = new StringBuilder("// ---- LOD shader extension fog ----\n")
                .append("layout(location = 40) uniform vec4 voxyExt_fogData[8];\n");
        StringBuilder all = new StringBuilder(
                "vec3 voxyExt_fogAll(vec3 rgb, float alpha, vec3 position, float dist, inout float builtIn) {\n");
        for (int i = 0; i < ids.length; i++) {
            if (fog[i].isBlank()) continue;
            String name = "voxyExt_fog" + i;
            if (split[i]) {
                out.append("void ").append(name).append("(vec3 position, float dist, inout vec3 transmittance, inout vec3 scattered, inout float builtIn) {\n");
                all.append("    {\n        vec3 transmittance = vec3(1.0);\n        vec3 scattered = vec3(0.0);\n        ")
                        .append(name).append("(position, dist, transmittance, scattered, builtIn);\n")
                        .append("        rgb = max(rgb * transmittance + scattered * alpha, vec3(0.0));\n    }\n");
            } else {
                out.append("void ").append(name).append("(inout vec3 colour, vec3 position, float dist, inout float builtIn) {\n");
                all.append("    {\n        float before = builtIn;\n        ")
                        .append(name).append("(rgb, position, dist, builtIn);\n")
                        .append("        if (alpha < 0.999) {\n            vec3 scattered = vec3(0.0);\n            ")
                        .append(name).append("(scattered, position, dist, before);\n")
                        .append("            rgb = max(rgb - scattered * (1.0 - alpha), vec3(0.0));\n        }\n    }\n");
            }
            appendBody(out, ids[i], fog[i]);
            out.append("}\n");
        }
        return out.append(all).append("    return rgb;\n}\n// ---- /LOD shader extension fog ----\n").toString();
    }

    /**
     * This frame's {@code voxyExt_fogData} (render thread; the array is reused). Filled whenever the bound composite
     * was compiled with fog code, even after the terrain shaders lost their extension code, so the fog code never reads
     * an all-zero array it did not ask for.
     */
    public static float[] fogData() {
        java.util.Arrays.fill(FOG_DATA, 0f);
        Snapshot s = snapshot();
        for (int i = 0; i < s.entries.length; i++) {
            Entry entry = s.entries[i];
            if (s.fog[i].isBlank() || entry.disabled()) {
                continue;
            }
            try {
                entry.extension.fogData(FOG_DATA);
            } catch (Throwable t) {
                fail(entry, "fogData", t);
            }
        }
        return FOG_DATA;
    }

    /** OR of every extension's material word for a block state (model bake thread). */
    public static int materialBitsFor(BlockState state) {
        if (ENTRIES.isEmpty() || !VoxyConfig.CONFIG.lodShaderExtensions) {
            return 0;
        }
        int bits = 0;
        //Model bake thread: the registered list itself, not the render thread's snapshot (which may not be read yet)
        for (Entry entry : ENTRIES) {
            if (entry.disabled()) continue;
            try {
                bits |= entry.extension.materialBitsFor(state);
            } catch (Throwable t) {
                fail(entry, "materialBitsFor", t);
            }
        }
        return bits;
    }

    public static boolean requires(int flag) {
        if (!active()) {
            return false;
        }
        return (snapshot().requiresAny & flag) != 0;
    }

    public static boolean anyAnimating() {
        if (!active()) {
            return false;
        }
        for (Entry entry : snapshot().entries) {
            if (entry.disabled()) continue;
            try {
                if (entry.extension.animating()) {
                    return true;
                }
            } catch (Throwable t) {
                fail(entry, "animating", t);
            }
        }
        return false;
    }

    /**
     * Render thread, right before each LOD terrain draw. NeoVoxy's program, vertex array, framebuffer and buffers are
     * bound; NeoVoxy binds them again afterwards, so an extension may bind its own buffers (not at the indices
     * NeoVoxy reserves, see {@code api.glsl}) and textures on units {@link #EXTENSION_UNIT_FIRST}-{@link #EXTENSION_UNIT_LAST}.
     */
    public static void beforeLodDraw(boolean translucent) {
        if (!active()) {
            return;
        }
        for (Entry entry : snapshot().entries) {
            entry.beforeFailed = false;
            if (entry.disabled()) continue;
            try {
                entry.extension.beforeLodDraw(translucent);
            } catch (Throwable t) {
                entry.beforeFailed = true;
                fail(entry, "beforeLodDraw", t);
            }
        }
    }

    /** API 5: after each LOD terrain draw (render thread). Skipped for an extension whose beforeLodDraw threw. */
    public static void afterLodDraw(boolean translucent) {
        if (!active()) {
            return;
        }
        for (Entry entry : snapshot().entries) {
            if (entry.disabled() || entry.beforeFailed) {
                entry.beforeFailed = false;
                continue;
            }
            try {
                entry.extension.afterLodDraw(translucent);
            } catch (Throwable t) {
                fail(entry, "afterLodDraw", t);
            }
        }
    }

    /** API 5: before the LOD composite (render thread). Runs whenever extensions are registered and active. */
    public static void beforeComposite() {
        if (!active()) {
            return;
        }
        for (Entry entry : snapshot().entries) {
            if (entry.disabled()) continue;
            try {
                entry.extension.beforeComposite();
            } catch (Throwable t) {
                fail(entry, "beforeComposite", t);
            }
        }
    }

    /** API 5: after the LOD composite (render thread). */
    public static void afterComposite() {
        if (!active()) {
            return;
        }
        for (Entry entry : snapshot().entries) {
            if (entry.disabled()) continue;
            try {
                entry.extension.afterComposite();
            } catch (Throwable t) {
                fail(entry, "afterComposite", t);
            }
        }
    }

    /**
     * API 5: the longest a still-camera LOD image may be reused while an extension animates, in nanoseconds: 0 when an
     * animating extension needs every frame (or is an API 4 extension, which cannot say), otherwise one frame at the
     * highest rate an animating extension asks for. -1 when no extension animates.
     */
    public static long animationIntervalNanos() {
        if (!active()) {
            return -1L;
        }
        Snapshot s = snapshot();
        int highest = -1;
        for (int i = 0; i < s.entries.length; i++) {
            Entry entry = s.entries[i];
            if (entry.disabled()) continue;
            try {
                if (!entry.extension.animating()) {
                    continue;
                }
                int hz = s.targetApi[i] >= 5 ? entry.extension.animationRefreshHz() : 0;
                if (hz <= 0) {
                    return 0L;
                }
                highest = Math.max(highest, hz);
            } catch (Throwable t) {
                fail(entry, "animationRefreshHz", t);
                return 0L;
            }
        }
        return highest < 0 ? -1L : 1_000_000_000L / highest;
    }

    /**
     * API 5: some active extension shades LOD water: an API 5 extension that declares {@link #REQUIRE_SHADES_WATER}, or
     * an API 4 extension with fragment statements (it cannot say, so NeoVoxy assumes it might).
     */
    public static boolean shadesWater() {
        return active() && snapshot().anyShadesWater;
    }

    /**
     * Defines for one LOD terrain program, or nothing when no extension is active. Both hooks always run in both passes
     * (see {@link #glsl()}), so the translucent pass always blends premultiplied.
     */
    public static void addDefines(DefineSink sink, boolean translucent, boolean dualSource) {
        if (!active()) {
            return;
        }
        sink.define("VOXY_EXT_API", API_VERSION);
        sink.define("VOXY_EXT_NATIVE", 1);
        sink.define("VOXY_EXT_VERTEX", 1);
        sink.define("VOXY_EXT_FRAGMENT", 1);
        if (translucent) {
            sink.define("VOXY_EXT_TRANSLUCENT", 1);
            if (dualSource) sink.define("VOXY_EXT_DUAL_SOURCE", 1);
            if (requires(REQUIRE_OPAQUE_DEPTH)) sink.define("VOXY_EXT_OPAQUE_DEPTH", 1);
        }
    }

    @FunctionalInterface
    public interface DefineSink {
        void define(String name, int value);
    }

    /*
     * AMD driver crash guard. On an RX 7900 XTX (atio6axx.dll 32.0.32015.7029) LOD draws crashed the driver (access
     * violation at one fixed offset, 7-20 s after joining) whenever extension code was compiled in and some LOD shader
     * stage (vertex or fragment, opaque or translucent pass) did not read the extension's uniform block: every feature
     * off (block declared, nothing reads it), Gale without Torrente (no translucent fragment statements), Lumis alone.
     * The program text compiles and links; keeping only the hooks and varyings live in every stage did not help
     * (tested, 1.43.4). So:
     * - the extension code is only compiled in when some extension has statements ({@link #hasStatements()});
     * - both hooks then run in both passes;
     * - each hook ends with an identity statement that reads the extension inputs, one member of every uniform block
     *   the extensions' common code declares (VOXY_EXT_KEEP_BLOCK_n, defined right after each declaration so it follows
     *   the extension's own #if around it) and extProjection.w (always 0, so it changes nothing at run time).
     * Integer bits only, so NaN or infinite values cannot leak into the output.
     */
    private static final Pattern UNIFORM_BLOCK =
            Pattern.compile("\\buniform\\s+\\w+\\s*\\{([^{}]*)\\}\\s*(\\w+)?\\s*(\\[[^\\]]*\\])?\\s*;");
    private static final Pattern MEMBER = Pattern.compile("(\\w+)\\s+(\\w+)\\s*(\\[[^\\]]*\\])?");
    private static final Pattern COMMENTS = Pattern.compile("//[^\\n]*|/\\*.*?\\*/", Pattern.DOTALL);
    private static final Pattern MEMBER_LAYOUT = Pattern.compile("layout\\s*\\([^)]*\\)");

    /** Common code with a VOXY_EXT_KEEP_BLOCK_n macro (a uint read from that block) after each uniform block. */
    /** 1.47.4: comments blanked to spaces, newlines kept, so every offset still points at the same text. */
    static String maskComments(String glsl) {
        Matcher comment = COMMENTS.matcher(glsl);
        if (!comment.find()) return glsl;
        char[] out = glsl.toCharArray();
        do {
            for (int i = comment.start(); i < comment.end(); i++) {
                if (out[i] != '\n') out[i] = ' ';
            }
        } while (comment.find());
        return new String(out);
    }

    //1.47.4: blocks are found in a copy without comments. A commented-out block was marked too, and its #define (on a
    // new line, so out of a // comment) named a block that does not exist: the extension's LOD code failed to compile
    static String markUniformBlocks(String common, List<String> macros) {
        Matcher block = UNIFORM_BLOCK.matcher(maskComments(common));
        StringBuilder out = new StringBuilder();
        int last = 0;
        while (block.find()) {
            String read = blockRead(block.group(1), block.group(2), block.group(3) != null);
            out.append(common, last, block.end());
            last = block.end();
            if (read != null) {
                String macro = "VOXY_EXT_KEEP_BLOCK_" + macros.size();
                macros.add(macro);
                out.append("\n#define ").append(macro).append(" (").append(read).append(")\n");
            }
        }
        return out.append(common, last, common.length()).toString();
    }

    /** A uint expression reading the first plain member of a uniform block, or null when it has none. */
    private static String blockRead(String members, String instance, boolean instanceArray) {
        String prefix = instance == null ? "" : instance + (instanceArray ? "[0]." : ".");
        for (String member : COMMENTS.matcher(members).replaceAll(" ").split(";")) {
            Matcher decl = MEMBER.matcher(MEMBER_LAYOUT.matcher(member).replaceAll(" ").trim());
            if (!decl.matches()) continue;
            String type = decl.group(1);
            String value = prefix + decl.group(2) + (decl.group(3) != null ? "[0]" : "");
            String bits = switch (type) {
                case "float" -> "floatBitsToUint(" + value + ")";
                case "vec2", "vec3", "vec4" -> "floatBitsToUint(" + value + ".x)";
                case "int", "bool" -> "uint(" + value + ")";
                case "ivec2", "ivec3", "ivec4", "bvec2", "bvec3", "bvec4" -> "uint(" + value + ".x)";
                case "uint" -> value;
                case "uvec2", "uvec3", "uvec4" -> value + ".x";
                default -> type.startsWith("mat") ? "floatBitsToUint(" + value + "[0][0])" : null;
            };
            if (bits != null) return bits;
        }
        return null;
    }

    private static String keepBits(List<String> macros) {
        StringBuilder out = new StringBuilder("    uint voxyExt_keepBits = 0u;// NeoVoxy: AMD crash guard (see LodShaderExtensions)\n");
        for (String macro : macros) {
            out.append("#ifdef ").append(macro).append("\n    voxyExt_keepBits ^= ").append(macro).append(";\n#endif\n");
        }
        return out.toString();
    }

    /**
     * Extension source for the {@code //@VOXY_EXT_CODE} marker: every extension's common code, then the two hook
     * functions with each extension's statements in their own block. Only compiled in while {@link #hasStatements()}.
     */
    public static String glsl() {
        if (!active()) {
            return "";
        }
        Snapshot s = snapshot();
        StringBuilder out = new StringBuilder("// ---- LOD shader extensions ----\n");
        List<String> blocks = new ArrayList<>();
        for (int i = 0; i < s.entries.length; i++) {
            String common = s.common[i];
            if (!common.isBlank()) {
                out.append("// ").append(s.entries[i].id).append('\n').append(markUniformBlocks(common, blocks)).append('\n');
            }
        }
        String keep = keepBits(blocks);
        //Each hook only in its own stage: the common code may keep stage-specific helpers behind VOXY_EXT_STAGE_*
        out.append("#if defined(VOXY_EXT_RUN_VERTEX) && defined(VOXY_EXT_STAGE_VERTEX)\nvoid voxyExt_vertex(inout VoxyExtVertex v) {\n");
        for (int i = 0; i < s.entries.length; i++) {
            appendBody(out, s.entries[i].id, s.vertex[i]);
        }
        out.append(keep).append("    v.vary.w += extProjection.w * float((v.material ^ v.quadFlags ^ v.light ^ voxyExt_keepBits) & 1u);\n");
        out.append("}\n#endif\n#if defined(VOXY_EXT_RUN_FRAGMENT) && defined(VOXY_EXT_STAGE_FRAGMENT)\nvoid voxyExt_fragment(inout VoxyExtFragment f) {\n");
        for (int i = 0; i < s.entries.length; i++) {
            appendBody(out, s.entries[i].id, s.fragment[i]);
        }
        out.append(keep).append("    f.colour.rgb *= 1.0 + extProjection.w * float((floatBitsToUint(f.vary.w) ^ f.material ^ f.quadFlags ^ voxyExt_keepBits) & 1u);\n");
        return out.append("}\n#endif\n// ---- /LOD shader extensions ----\n").toString();
    }

    private static void appendBody(StringBuilder out, String id, String body) {
        if (body.isBlank()) {
            return;
        }
        out.append("    {// ").append(id).append('\n').append(body);
        if (!body.endsWith("\n")) {
            out.append('\n');
        }
        out.append("    }\n");
    }

    /** One line per extension for {@code /voxy debug ext}. */
    public static String describe() {
        StringBuilder out = new StringBuilder("LOD shader extensions: API ").append(API_VERSION)
                .append(", ").append(active() ? "active" : (ENTRIES.isEmpty() ? "none registered" : "inactive"));
        if (!VoxyConfig.CONFIG.lodShaderExtensions) out.append(" (option off)");
        if (IrisUtil.irisShaderPackEnabled()) out.append(" (shader pack on)");
        if (compileFailure != null) out.append(" (compile failed: ").append(compileFailure).append(')');
        if (fogCompileFailure != null) out.append(" (fog compile failed: ").append(fogCompileFailure).append(')');
        Snapshot s = snapshot();
        if (!ENTRIES.isEmpty() && !s.anyStatements) out.append(" (no statements: not compiled in)");
        for (Entry entry : ENTRIES) {
            out.append("\n- ").append(entry.id);
            if (entry.disabled()) {
                out.append(" DISABLED: ").append(entry.disabledReason);
                continue;
            }
            int i = s.indexOf(entry);
            if (i < 0) {
                out.append(" (not in the current build)");
                continue;
            }
            int requires = s.requires[i];
            out.append(s.vertex[i].isBlank() ? "" : " vertex")
                    .append(s.fragment[i].isBlank() ? "" : " fragment")
                    .append((requires & REQUIRE_OPAQUE_DEPTH) != 0 ? " opaque-depth" : "")
                    .append((requires & REQUIRE_UNMERGED_FOLIAGE) != 0 ? " unmerged-foliage" : "")
                    .append((requires & REQUIRE_SECTION_EMITTERS) != 0 ? " section-emitters" : "")
                    .append((requires & REQUIRE_SECTION_COLUMNS) != 0 ? " section-columns" : "")
                    .append(s.fog[i].isBlank() ? "" : s.fogSplit[i] ? " fog-split" : " fog")
                    .append(" api ").append(s.targetApi[i])
                    .append(s.targetApi[i] >= 5 && (requires & REQUIRE_SHADES_WATER) != 0 ? " shades-water" : "");
            try {
                if (entry.extension.animating()) {
                    out.append(" animating ").append(s.targetApi[i] >= 5
                            ? entry.extension.animationRefreshHz() + " Hz" : "every frame");
                }
            } catch (Throwable t) {
                out.append(" (animating threw)");
            }
            int failures = entry.failures.get();
            if (failures != 0) out.append(" failures ").append(failures);
        }
        return out.toString();
    }

    /** Logs a throw once per extension and method; disables the extension after {@link #MAX_FAILURES} throws. */
    private static void fail(Entry entry, String what, Throwable t) {
        if (entry.logged.add(what)) {
            Logger.error("LOD shader extension " + entry.id + " failed in " + what + " (logged once per method)", t);
        }
        if (entry.failures.incrementAndGet() >= MAX_FAILURES) {
            disable(entry, "it threw " + MAX_FAILURES + " times (last in " + what + ")", null, true);
        }
    }
}
