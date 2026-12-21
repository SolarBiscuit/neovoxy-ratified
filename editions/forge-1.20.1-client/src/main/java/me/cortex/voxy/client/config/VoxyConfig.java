package me.cortex.voxy.client.config;

import com.google.gson.FieldNamingPolicy;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.util.cpu.CpuLayout;
import me.cortex.voxy.commonImpl.VoxyCommon;

import java.io.IOException;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
//? if 1.20.1
import me.jellysquid.mods.sodium.client.gui.options.storage.OptionStorage;

/** 1.20.1 Forge 的客户端配置；字段名保持旧 JSON 格式以兼容已有存档。 */
public class VoxyConfig
//? if 1.20.1
    implements OptionStorage<VoxyConfig>
{
    public enum LeafLodMode {
        FAST,
        BALANCED,
        QUALITY
    }

    public static final int MIN_REQUEST_DISTANCE = 8;
    public static final int MAX_REQUEST_DISTANCE = 48;
    public static final float MIN_SUBDIVISION_SIZE = 28.0f;
    public static final float MAX_SUBDIVISION_SIZE = 1024.0f;
    public static final int DEFAULT_RENDER_QUALITY_LEVEL = 3;
    public static final int MAX_DISTANT_GENERATION_RADIUS = 2048;
    // Off, Low, Medium, High: share of a node that must be hidden before it keeps its coarser mesh
    private static final float[] HIDDEN_LOD_THRESHOLDS = {0.0f, 0.9f, 0.75f, 0.5f};
    private static final float[] RENDER_QUALITY_SIZES = {1024, 768, 512, 256, 123, 64, 28};
    private static final Gson GSON = new GsonBuilder()
            .setFieldNamingPolicy(FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
            .setPrettyPrinting()
            .excludeFieldsWithModifiers(Modifier.PRIVATE, Modifier.STATIC, Modifier.TRANSIENT)
            .create();

    public static VoxyConfig CONFIG = loadOrCreate();

    public boolean enabled = true;
    public boolean enableRendering = true;
    public boolean ingestEnabled = true;
    public float sectionRenderDistance = 16;
    public int serviceThreads = (int) Math.max(CpuLayout.getCoreCount()/1.5, 1);
    public float subDivisionSize = RENDER_QUALITY_SIZES[DEFAULT_RENDER_QUALITY_LEVEL];
    public int skyFogDistance = 96;
    public float fogIntensity = 1.0f;
    public float fogDensity = 0.0f;
    public boolean adaptCloudDistance = true;
    public int cloudDistance = 0;
    public boolean dontUseSodiumBuilderThreads = false;
    public int renderPressure = 2;
    public String leafLodMode = "balanced";
    public int earthCurveRatio = 0;
    public int fogDistancePercent = 100;
    /** {@link #BIOME_BLEND_VIDEO_SETTINGS} follows the vanilla Biome Blend video setting. */
    public int biomeBlendRadius = BIOME_BLEND_VIDEO_SETTINGS;
    public String biomeBlendScope = "water";
    //Circular vanilla -> LOD transition. 1.46.0: always on (config file only, no longer in Video Settings); see
    // docs/LOD-HANDOFF-PLAN-1.20.1.md
    public boolean enableLodBoundaryFade = true;
    public int lodBoundaryFadeLength = 16;
    public int lodBoundaryInset = 8;
    public boolean enableExtendedRequestDistance = false;
    public int requestDistance = 48;
    public boolean showJoinMessage = true;
    public boolean upgradeCleanupNoticeShown = false;
    public boolean distantBeacons = true;
    public int distantBeaconMaxChunks = 0;
    public boolean distantContraptions = true;
    public int distantContraptionMaxChunks = 0;
    public boolean distantTrains = true;
    public int distantTrainMaxChunks = 0;
    public boolean distantTracks = true;
    public int distantTrackMaxChunks = 0;
    public boolean distantKinetics = true;
    public int distantKineticMaxChunks = 0;
    public boolean distantGeneration = false;
    public int distantGenerationRadius = 0;
    public int distantGenerationConcurrency = 8;
    public boolean distantGenerationHud = true;
    public boolean xaeroMapSync = false;
    public boolean lodBlacklistEnabled = true;
    public java.util.List<String> lodBlacklist = new java.util.ArrayList<>();
    public int lodDistanceFalloff = 0;
    public int hiddenLodCoarsening = 0;
    //LOD geometry VRAM budget in MB, 0 = automatic (sized from the card's VRAM)
    public int lodMemoryBudgetMb = 0;
    //1.47.4 (M1): heap for idle LOD sections in MB per world, 0 = automatic (a 64th of the max heap, 64-512 MB). Read when
    // a world opens (WorldEngine.sectionCacheSizeForMb)
    public int sectionCacheMb = 0;

    public String ssaoMode;

    public boolean useEnvironmentalFog = true;
    public boolean impersonateDistantHorizons = true;
    public boolean applyResourcePackLeaves = true;
    public boolean bathymetryCompatibility = true;
    public boolean environmentalWaterCompatibility = true;
    public boolean twigsCompatibility = true;//Twigs pebbles/twigs/seashells: rotated variants, lowered on RatSlabs slabs
    //LOD shader extensions (me.cortex.voxy.client.api.ext): other mods' LOD water shading / foliage sway
    public boolean lodShaderExtensions = true;
    public boolean lodExtDualSource = true;//per-channel water transmittance (dual-source blending)
    public boolean lodWaterBlend = true;//circular transition: water blended smoothly by distance instead of dithered
    //1.44.3: with LOD shader extensions that shade water (fragment code), the band keeps the vanilla water up to the
    // vanilla edge instead of mixing the LOD water over it: two shaded water layers stacked their sky reflections and
    // lost the per-channel transmittance (a pale ring that moved with the player). Off: the 1.43 blend.
    //1.46.0: off by default and config file only: the water blend makes the LOD side opaque first, so the layers no
    // longer stack (a hard water ring at the chunk edge is what this option leaves)
    public boolean lodWaterSwitchWithExtensions = false;
    //1.46.0: one-time config migrations already applied (absent in older files, so 0 there)
    public int configRevision = 0;
    private static final int CONFIG_REVISION = 1;
    public boolean debugCompositeView = false;//1.44.4: /voxy debug composite view from the config file (test runs); not in the screen
    public boolean lodLandBlend = true;//circular transition: land and leaves cross-faded where vanilla and LOD agree (config file only)
    public int lodAnimationRefresh = 0;//animated extensions: 0 full (no still-camera reuse), 1 capped (reuse <= 33 ms), 2 off (old 50 ms reuse)

    //GPU efficiency (docs/GPU-EFFICIENCY-AUDIT-1.20.1.md)
    public boolean reuseLodImageWhenStill = true;//redraw only the composite while nothing changes
    public boolean capLodDetailAt1080p = true;//above 1080p the quality threshold keeps the 1080p screen fraction
    public boolean mergeLodWater = true;//1.47.0: flat LOD water drawn as merged quads instead of one quad per voxel
    public float lodGpuBudgetMs = 4.0f;//LOD pipeline GPU ms per frame before precision is coarsened at runtime, 0 = off
    public int lodRefreshRate = 0;//full LOD renders per second, reprojected in between; 0 = every frame
    public boolean caveCulling = false;//mesh unlit covered cave air as solid
    public boolean distantLeafCubes = false;//leaf cards past distantLeafCubeDistance are drawn as solid cubes
    public float distantLeafCubeDistance = 1.0f;//same units as sectionRenderDistance (x512 blocks)

    /** Distance (blocks) from which leaf cards become solid cubes, never past the LOD distance; 0 when off. */
    public float getDistantLeafCubeBlocks() {
        return this.distantLeafCubes ? Math.min(this.distantLeafCubeDistance, this.sectionRenderDistance) * 512.0f : 0.0f;
    }

    public int getRenderPressureLevel() {
        if (this.renderPressure < 0 || this.renderPressure > 4) this.renderPressure = 2;
        return this.renderPressure;
    }

    /** 将旧版细分值映射到设置页使用的七档渲染精度。 */
    public int getRenderQualityLevel() {
        if (!Float.isFinite(this.subDivisionSize) || this.subDivisionSize <= 0) {
            return DEFAULT_RENDER_QUALITY_LEVEL;
        }
        int closest = 0;
        double distance = Double.POSITIVE_INFINITY;
        for (int i = 0; i < RENDER_QUALITY_SIZES.length; i++) {
            double candidate = Math.abs(Math.log(this.subDivisionSize / RENDER_QUALITY_SIZES[i]));
            if (candidate < distance) {
                closest = i;
                distance = candidate;
            }
        }
        return closest;
    }

    /** 将设置页档位转换回兼容旧配置格式的细分值。 */
    public void setRenderQualityLevel(int level) {
        this.subDivisionSize = RENDER_QUALITY_SIZES[clamp(level, 0, RENDER_QUALITY_SIZES.length - 1)];
    }

    public LeafLodMode getLeafLodMode() {
        if (this.leafLodMode == null) return LeafLodMode.BALANCED;
        try {
            return LeafLodMode.valueOf(this.leafLodMode.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return LeafLodMode.BALANCED;
        }
    }

    public void setLeafLodMode(LeafLodMode mode) {
        this.leafLodMode = mode.name().toLowerCase(Locale.ROOT);
    }

    public static final int BIOME_BLEND_VIDEO_SETTINGS = -1;

    /** LOD biome blend radius in blocks; by default the vanilla value, so LOD colours blend like the terrain beside them. */
    public int effectiveBiomeBlendRadius() {
        if (this.biomeBlendRadius >= 0) return this.biomeBlendRadius;
        try {
            return net.minecraft.client.Minecraft.getInstance().options.biomeBlendRadius().get();
        } catch (Throwable ignored) {
            return 2;
        }
    }

    public SSAO.SSAOMode getSSAOMode() {
        if (this.ssaoMode == null) return SSAO.SSAOMode.AUTO;
        try {
            return SSAO.SSAOMode.valueOf(this.ssaoMode.toUpperCase(Locale.ROOT));
        } catch (Exception e) { return SSAO.SSAOMode.AUTO; }
    }

    public void setSSAOMode(SSAO.SSAOMode mode) {
        this.ssaoMode = mode.name().toLowerCase(Locale.ROOT);
    }

    private static VoxyConfig loadOrCreate() {
        if (VoxyCommon.isAvailable()) {
            var path = getConfigPath();
            if (Files.exists(path)) {
                //1.47.4: UTF-8 like save() (FileReader used the platform charset), and a file Gson cannot parse is kept
                // beside the new one instead of failing class init (the game did not start) or being overwritten
                try (var reader = Files.newBufferedReader(path, java.nio.charset.StandardCharsets.UTF_8)) {
                    var conf = GSON.fromJson(reader, VoxyConfig.class);
                    if (conf != null) {
                        conf.sanitize();
                        if (conf.migrate()) {
                            conf.save();
                        }
                        return conf;
                    } else {
                        Logger.error("Failed to load voxy config, resetting");
                    }
                } catch (IOException | RuntimeException e) {
                    Logger.error("Could not parse config, resetting it to the defaults", e);
                    keepBrokenConfig(path);
                }
            }
            Logger.info("Config doesnt exist, creating new");
            var config = new VoxyConfig();
            config.configRevision = CONFIG_REVISION;
            config.save();
            return config;
        } else {
            var config = new VoxyConfig();
            config.enabled = false;
            config.enableRendering = false;
            return config;
        }
    }

    public void save() {
        if (!VoxyCommon.isAvailable()) {
            Logger.info("Not saving config since voxy is unavalible");
            return;
        }

        this.sanitize();
        Path path = getConfigPath();
        Path temporary = path.resolveSibling(path.getFileName() + ".tmp");
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(temporary, GSON.toJson(this));
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            Logger.error("Failed to write config file", e);
            try { Files.deleteIfExists(temporary); } catch (IOException ignored) {}
        }
    }

    /**
     * One-time changes for configs written by older versions; true when something changed. Revision 1 (1.46.0): the
     * circular transition is always on, and shaded water blends instead of switching at the chunk edge.
     */
    private boolean migrate() {
        if (this.configRevision >= CONFIG_REVISION) {
            return false;
        }
        if (this.configRevision < 1) {
            this.enableLodBoundaryFade = true;
            this.lodWaterSwitchWithExtensions = false;
        }
        this.configRevision = CONFIG_REVISION;
        Logger.info("Voxy config migrated to revision " + CONFIG_REVISION);
        return true;
    }

    public void sanitize() {
        this.sectionRenderDistance = clamp(this.sectionRenderDistance, 2.0f, 64.0f);
        this.subDivisionSize = clamp(this.subDivisionSize, MIN_SUBDIVISION_SIZE, MAX_SUBDIVISION_SIZE);
        this.skyFogDistance = clamp(this.skyFogDistance, 0, 1024);
        this.fogIntensity = clamp(this.fogIntensity, 0.0f, 1.0f);
        this.fogDensity = clamp(this.fogDensity, 0.0f, 1.0f);
        this.fogDistancePercent = clamp(this.fogDistancePercent, 5, 200);
        this.biomeBlendRadius = clamp(this.biomeBlendRadius, BIOME_BLEND_VIDEO_SETTINGS, 7);
        this.lodBoundaryFadeLength = clamp(this.lodBoundaryFadeLength, 8, 64);
        this.lodBoundaryInset = clamp(this.lodBoundaryInset, 8, 32);
        this.lodAnimationRefresh = clamp(this.lodAnimationRefresh, 0, 2);
        this.distantLeafCubeDistance = clamp(this.distantLeafCubeDistance, 1.0f / 16.0f, 64.0f);//one slider step
        this.requestDistance = clamp(this.requestDistance, MIN_REQUEST_DISTANCE, MAX_REQUEST_DISTANCE);
        this.distantBeaconMaxChunks = clamp(this.distantBeaconMaxChunks, 0, 512);
        this.distantContraptionMaxChunks = clamp(this.distantContraptionMaxChunks, 0, 512);
        this.distantTrainMaxChunks = clamp(this.distantTrainMaxChunks, 0, 512);
        this.distantTrackMaxChunks = clamp(this.distantTrackMaxChunks, 0, 512);
        this.distantKineticMaxChunks = clamp(this.distantKineticMaxChunks, 0, 512);
        if (this.lodBlacklist == null) this.lodBlacklist = new java.util.ArrayList<>();
        this.distantGenerationRadius = clamp(this.distantGenerationRadius, 0, MAX_DISTANT_GENERATION_RADIUS);
        this.distantGenerationConcurrency = clamp(this.distantGenerationConcurrency, 1, 64);
        // Same range as the slider; a hand-edited 0 or negative value breaks the service thread pool
        this.serviceThreads = clamp(this.serviceThreads, 1, Runtime.getRuntime().availableProcessors() * 2);
        this.lodGpuBudgetMs = clamp(this.lodGpuBudgetMs, 0.0f, 10.0f);
        this.lodRefreshRate = clamp(this.lodRefreshRate, 0, 240);
        this.lodDistanceFalloff = clamp(this.lodDistanceFalloff, 0, 8);
        this.hiddenLodCoarsening = clamp(this.hiddenLodCoarsening, 0, HIDDEN_LOD_THRESHOLDS.length - 1);
        this.lodMemoryBudgetMb = this.lodMemoryBudgetMb <= 0 ? 0 : clamp(this.lodMemoryBudgetMb, 256, 16384);
        this.sectionCacheMb = this.sectionCacheMb <= 0 ? 0 : clamp(this.sectionCacheMb, 16, 2048);
        if (!"water".equals(this.biomeBlendScope) && !"water_grass".equals(this.biomeBlendScope)) {
            this.biomeBlendScope = "water";
        }
        this.setLeafLodMode(this.getLeafLodMode());
    }

    //Quick presets: 1 = low-end (4GB VRAM / weaker GPUs), 2 = standard (defaults). Only touch performance settings.
    public static final int PRESET_CUSTOM = 0;
    public static final int PRESET_LOW_END = 1;
    public static final int PRESET_STANDARD = 2;

    public void applyPreset(int preset) {
        if (preset == PRESET_LOW_END) {
            this.setRenderQualityLevel(2);
            this.sectionRenderDistance = Math.min(this.sectionRenderDistance, 8.0f);
            this.setLeafLodMode(LeafLodMode.FAST);
            this.lodDistanceFalloff = 4;
            this.hiddenLodCoarsening = 1;
            this.renderPressure = 1;
            this.lodMemoryBudgetMb = 0;
        } else if (preset == PRESET_STANDARD) {
            this.setRenderQualityLevel(DEFAULT_RENDER_QUALITY_LEVEL);
            this.sectionRenderDistance = 16.0f;
            this.setLeafLodMode(LeafLodMode.BALANCED);
            this.lodDistanceFalloff = 0;
            this.hiddenLodCoarsening = 0;
            this.renderPressure = 2;
            this.lodMemoryBudgetMb = 0;
        }
    }

    /** Which preset the current settings match (PRESET_CUSTOM if none). */
    public int getMatchingPreset() {
        boolean common = this.lodMemoryBudgetMb == 0;
        if (common && this.getRenderQualityLevel() == 2 && this.sectionRenderDistance <= 8.0f
                && this.getLeafLodMode() == LeafLodMode.FAST && this.lodDistanceFalloff == 4
                && this.hiddenLodCoarsening == 1 && this.getRenderPressureLevel() == 1) {
            return PRESET_LOW_END;
        }
        if (common && this.getRenderQualityLevel() == DEFAULT_RENDER_QUALITY_LEVEL && this.sectionRenderDistance == 16.0f
                && this.getLeafLodMode() == LeafLodMode.BALANCED && this.lodDistanceFalloff == 0
                && this.hiddenLodCoarsening == 0 && this.getRenderPressureLevel() == 2) {
            return PRESET_STANDARD;
        }
        return PRESET_CUSTOM;
    }

    public int getRequestDistance() {
        return clamp(this.requestDistance, MIN_REQUEST_DISTANCE, MAX_REQUEST_DISTANCE);
    }

    public int getLodRenderDistanceBlocks() {
        return clamp(Math.round(this.sectionRenderDistance * 32.0f * 16.0f), 64, 32768);
    }

    /** Generation radius in chunks; 0 in the config follows the LOD render distance. */
    public int getDistantGenerationRadiusChunks() {
        int radius = this.distantGenerationRadius > 0 ? this.distantGenerationRadius : this.getLodRenderDistanceBlocks() / 16;
        return clamp(radius, 1, MAX_DISTANT_GENERATION_RADIUS);
    }

    /** How many LOD levels coarser nodes may get at the edge of the LOD distance (slider step is 0.25). */
    public float getLodFalloffLevels() {
        return clamp(this.lodDistanceFalloff, 0, 8) * 0.25f;
    }

    /** Fraction of a node hidden behind last frame's depth at which it stops refining; 0 is off. */
    public float getHiddenLodCoarsenThreshold() {
        return HIDDEN_LOD_THRESHOLDS[clamp(this.hiddenLodCoarsening, 0, HIDDEN_LOD_THRESHOLDS.length - 1)];
    }

    private static int clamp(int value, int min, int max) { return Math.max(min, Math.min(max, value)); }
    //1.47.4: Gson reads NaN and Infinity (lenient), and Math.max/min pass NaN through
    private static float clamp(float value, float min, float max) { return Float.isFinite(value) ? Math.max(min, Math.min(max, value)) : min; }

    private static void keepBrokenConfig(Path path) {
        try {
            var broken = path.resolveSibling(path.getFileName() + ".broken");
            Files.move(path, broken, StandardCopyOption.REPLACE_EXISTING);
            Logger.warn("The unreadable config was kept as " + broken);
        } catch (IOException | RuntimeException e) {
            Logger.error("Could not keep the unreadable config", e);
        }
    }

    private static Path getConfigPath() {
        return VoxyCommon.getPlatformUtil().getConfigDir().resolve("voxy-config.json");
    }

    //? if 1.20.1 {
    @Override
    public VoxyConfig getData() {
        return this;
    }
    //? }

    public boolean isRenderingEnabled() {
        return VoxyCommon.isAvailable() && this.enabled && this.enableRendering;
    }
}
