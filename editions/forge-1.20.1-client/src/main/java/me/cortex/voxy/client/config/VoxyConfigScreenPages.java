package me.cortex.voxy.client.config;

import me.cortex.voxy.client.core.rendering.util.VramBudget;
import com.google.common.collect.ImmutableList;
import me.cortex.voxy.client.ClientSessionEvents;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.client.core.SSAO;
import me.cortex.voxy.client.core.util.IrisUtil;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.jellysquid.mods.sodium.client.gui.options.OptionFlag;
import me.jellysquid.mods.sodium.client.gui.options.OptionGroup;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpl;
import me.jellysquid.mods.sodium.client.gui.options.OptionImpact;
import me.jellysquid.mods.sodium.client.gui.options.OptionPage;
import me.jellysquid.mods.sodium.client.gui.options.control.CyclingControl;
import me.jellysquid.mods.sodium.client.gui.options.control.SliderControl;
import me.jellysquid.mods.sodium.client.gui.options.control.TickBoxControl;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** 1.20.1 Forge 的 Sodium 配置页。每个页面只负责一类运行时设置。 */
public abstract class VoxyConfigScreenPages {
    private static final int MAX_RENDER_DISTANCE = 64 * 16;

    private static final Component[] SSAO_MODE_LABELS = {
            Component.translatable("voxy.config.general.ssao_mode.off"),
            Component.translatable("voxy.config.general.ssao_mode.auto"),
            Component.translatable("voxy.config.general.ssao_mode.basic"),
            Component.translatable("voxy.config.general.ssao_mode.better"),
            Component.translatable("voxy.config.general.ssao_mode.best")
    };
    private VoxyConfigScreenPages() {
    }

    public static List<OptionPage> pages() {
        VoxyConfig storage = VoxyConfig.CONFIG;
        return List.of(
                generalPage(storage),
                renderingPage(storage),
                compatibilityPage(storage));
    }

    private static OptionPage generalPage(VoxyConfig storage) {
        List<OptionGroup> groups = new ArrayList<>();
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.enabled"))
                        .setTooltip(Component.translatable("voxy.config.general.enabled.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.enabled = value;
                            if (value && ClientSessionEvents.inSession) {
                                VoxyCommon.createInstance();
                            }
                            if (!value) {
                                var holder = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
                                if (holder != null) {
                                    holder.voxy$shutdownRenderer();
                                }
                                VoxyCommon.shutdownInstance();
                            }
                            try {
                                IrisUtil.reload();
                            } catch (Throwable ignored) {
                            }
                        }, s -> s.enabled)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.earthCurveRatio"))
                        .setTooltip(Component.translatable("voxy.config.general.earthCurveRatio.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 10000, 50,
                                value -> Component.literal(value == 0 ? "Off" : Integer.toString(value))))
                        .setBinding((s, value) -> s.earthCurveRatio = value, s -> s.earthCurveRatio)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.serviceThreads"))
                        .setTooltip(Component.translatable("voxy.config.general.serviceThreads.tooltip"))
                        .setControl(option -> new SliderControl(option, 1,
                                Runtime.getRuntime().availableProcessors() * 2, 1,
                                value -> Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> {
                            s.serviceThreads = value;
                            var instance = VoxyCommon.getInstance();
                            if (instance != null) {
                                instance.updateDedicatedThreads();
                            }
                        }, s -> s.serviceThreads)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.useSodiumBuilder"))
                        .setTooltip(Component.translatable("voxy.config.general.useSodiumBuilder.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setImpact(OptionImpact.VARIES)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .setBinding((s, value) -> {
                            s.dontUseSodiumBuilderThreads = !value;
                            var instance = VoxyCommon.getInstance();
                            if (instance != null) {
                                instance.updateDedicatedThreads();
                            }
                        }, s -> !s.dontUseSodiumBuilderThreads)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.ingest"))
                        .setTooltip(Component.translatable("voxy.config.general.ingest.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.ingestEnabled = value, s -> s.ingestEnabled)
                        .setImpact(OptionImpact.MEDIUM)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.showJoinMessage"))
                        .setTooltip(Component.translatable("voxy.config.general.showJoinMessage.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.showJoinMessage = value, s -> s.showJoinMessage)
                        .build())
                .build());

        return page("voxy.config.group.general", groups);
    }

    private static OptionPage renderingPage(VoxyConfig storage) {
        List<OptionGroup> groups = new ArrayList<>();
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.rendering"))
                        .setTooltip(Component.translatable("voxy.config.general.rendering.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.enableRendering = value;
                            var holder = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
                            if (holder != null) {
                                if (value) {
                                    holder.voxy$createRenderer();
                                } else {
                                    holder.voxy$shutdownRenderer();
                                }
                            }
                            try {
                                IrisUtil.reload();
                            } catch (Throwable ignored) {
                            }
                        }, s -> s.enableRendering)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.subDivisionSize"))
                        .setTooltip(Component.translatable("voxy.config.general.subDivisionSize.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 6, 1,
                                value -> Component.translatable("voxy.config.general.renderQuality." + value)))
                        .setBinding((s, value) -> s.setRenderQualityLevel(value), VoxyConfig::getRenderQualityLevel)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.renderDistance"))
                        .setTooltip(Component.translatable("voxy.config.general.renderDistance.tooltip"))
                        .setControl(option -> new SliderControl(option, 10, MAX_RENDER_DISTANCE, 1,
                                value -> Component.literal(Integer.toString(value * 2))))
                        .setBinding((s, value) -> {
                            s.sectionRenderDistance = value / 16.0f;
                            var holder = (IGetVoxyRenderSystem) Minecraft.getInstance().levelRenderer;
                            if (holder != null) {
                                var renderer = holder.voxy$getRenderSystem();
                                if (renderer != null) {
                                    renderer.setRenderDistance(s.sectionRenderDistance);
                                }
                            }
                        }, s -> Math.min(MAX_RENDER_DISTANCE, Math.round(s.sectionRenderDistance * 16)))
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.renderPressure"))
                        .setTooltip(Component.translatable("voxy.config.general.renderPressure.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 4, 1,
                                value -> Component.translatable("voxy.config.general.renderPressure." + value)))
                        .setBinding((s, value) -> s.renderPressure = value, VoxyConfig::getRenderPressureLevel)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.leafLodMode"))
                        .setTooltip(Component.translatable("voxy.config.general.leafLodMode.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 2, 1,
                                value -> Component.translatable("voxy.config.general.leafLodMode."
                                        + VoxyConfig.LeafLodMode.values()[value].name().toLowerCase(Locale.ROOT))))
                        .setBinding((s, value) -> s.setLeafLodMode(VoxyConfig.LeafLodMode.values()[value]),
                                s -> s.getLeafLodMode().ordinal())
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.biomeBlendRadius"))
                        .setTooltip(Component.translatable("voxy.config.general.biomeBlendRadius.tooltip"))
                        .setControl(option -> new SliderControl(option, VoxyConfig.BIOME_BLEND_VIDEO_SETTINGS, 7, 1,
                                value -> value == VoxyConfig.BIOME_BLEND_VIDEO_SETTINGS
                                        ? Component.translatable("voxy.config.general.biomeBlendRadius.video",
                                                Minecraft.getInstance().options.biomeBlendRadius().get())
                                        : value == 0
                                        ? Component.translatable("voxy.config.general.biomeBlendRadius.off")
                                        : Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.biomeBlendRadius = value, s -> s.biomeBlendRadius)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.lodBoundaryFadeLength"))
                        .setTooltip(Component.translatable("voxy.config.general.lodBoundaryFadeLength.tooltip"))
                        .setControl(option -> new SliderControl(option, 8, 64, 1, value -> Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.lodBoundaryFadeLength = value, s -> s.lodBoundaryFadeLength)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.lodBoundaryInset"))
                        .setTooltip(Component.translatable("voxy.config.general.lodBoundaryInset.tooltip"))
                        .setControl(option -> new SliderControl(option, 8, 32, 1, value -> Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.lodBoundaryInset = value, s -> s.lodBoundaryInset)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .build());

        //GPU efficiency (docs/GPU-EFFICIENCY-AUDIT-1.20.1.md)
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.perf.reuseLodImage"))
                        .setTooltip(Component.translatable("voxy.config.perf.reuseLodImage.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.reuseLodImageWhenStill = value, s -> s.reuseLodImageWhenStill)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.perf.lodGpuBudget"))
                        .setTooltip(Component.translatable("voxy.config.perf.lodGpuBudget.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 10, 1,
                                value -> value == 0 ? Component.translatable("voxy.config.perf.lodGpuBudget.off")
                                        : Component.translatable("voxy.config.perf.lodGpuBudget.ms", value)))
                        .setBinding((s, value) -> s.lodGpuBudgetMs = value, s -> Math.round(s.lodGpuBudgetMs))
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.perf.lodRefreshRate"))
                        .setTooltip(Component.translatable("voxy.config.perf.lodRefreshRate.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, me.cortex.voxy.client.core.rendering.LodFrameShaping.REFRESH_RATES.length - 1, 1,
                                index -> {
                                    int hz = me.cortex.voxy.client.core.rendering.LodFrameShaping.REFRESH_RATES[index];
                                    return hz == 0 ? Component.translatable("voxy.config.perf.lodRefreshRate.every")
                                            : Component.translatable("voxy.config.perf.lodRefreshRate.hz", hz);
                                }))
                        .setBinding((s, index) -> s.lodRefreshRate = me.cortex.voxy.client.core.rendering.LodFrameShaping.REFRESH_RATES[index],
                                s -> {
                                    int[] rates = me.cortex.voxy.client.core.rendering.LodFrameShaping.REFRESH_RATES;
                                    for (int i = 0; i < rates.length; i++) if (rates[i] == s.lodRefreshRate) return i;
                                    return 0;
                                })
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.perf.capLodDetail"))
                        .setTooltip(Component.translatable("voxy.config.perf.capLodDetail.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.capLodDetailAt1080p = value, s -> s.capLodDetailAt1080p)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.perf.mergeLodWater"))
                        .setTooltip(Component.translatable("voxy.config.perf.mergeLodWater.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.mergeLodWater = value, s -> s.mergeLodWater)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.perf.caveCulling"))
                        .setTooltip(Component.translatable("voxy.config.perf.caveCulling.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.caveCulling = value, s -> s.caveCulling)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.perf.distantLeafCubes"))
                        .setTooltip(Component.translatable("voxy.config.perf.distantLeafCubes.tooltip"))
                        //One slider for the old checkbox and distance: 0 = off, otherwise the distance in the same steps
                        // and units as the LOD render distance slider (shown in chunks)
                        .setControl(option -> new SliderControl(option, 0, MAX_RENDER_DISTANCE, 1,
                                value -> value == 0
                                        ? Component.translatable("voxy.config.perf.distantLeafCubes.off")
                                        : value >= Math.round(VoxyConfig.CONFIG.sectionRenderDistance * 16)
                                        ? Component.translatable("voxy.config.perf.distantLeafCubeDistance.lodMax", value * 2)
                                        : Component.literal(Integer.toString(value * 2))))
                        .setBinding((s, value) -> {
                                    s.distantLeafCubes = value > 0;
                                    if (value > 0) s.distantLeafCubeDistance = value / 16.0f;
                                },
                                s -> s.distantLeafCubes ? Math.max(1, Math.min(MAX_RENDER_DISTANCE, Math.round(s.distantLeafCubeDistance * 16))) : 0)
                        .setImpact(OptionImpact.MEDIUM)
                        .build())
                .build());

        OptionImpl<VoxyConfig, Boolean> adaptCloudDistance = OptionImpl.createBuilder(boolean.class, storage)
                .setName(Component.translatable("voxy.config.general.adaptCloudDistance"))
                .setTooltip(Component.translatable("voxy.config.general.adaptCloudDistance.tooltip"))
                .setControl(TickBoxControl::new)
                .setBinding((s, value) -> s.adaptCloudDistance = value, s -> s.adaptCloudDistance)
                .setImpact(OptionImpact.LOW)
                .build();
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.general.render_fog"))
                        .setTooltip(Component.translatable("voxy.config.general.render_fog.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.useEnvironmentalFog = value, s -> s.useEnvironmentalFog)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(SSAO.SSAOMode.class, storage)
                        .setName(Component.translatable("voxy.config.general.ssao_mode"))
                        .setTooltip(Component.translatable("voxy.config.general.ssao_mode.tooltip"))
                        .setControl(option -> new CyclingControl<>(option, SSAO.SSAOMode.class,
                                SSAO_MODE_LABELS))
                        .setBinding((s, value) -> {
                            s.setSSAOMode(value);
                            reloadActiveRenderer();
                        }, VoxyConfig::getSSAOMode)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(adaptCloudDistance)
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.cloudDistance"))
                        .setTooltip(Component.translatable("voxy.config.general.cloudDistance.tooltip"))
                        .setEnabled(!adaptCloudDistance.getValue())
                        .setControl(option -> new SliderControl(option, 0, 2048, 2, value ->
                                adaptCloudDistance.getValue()
                                        ? Component.translatable("voxy.config.general.adaptive")
                                        : value < 1
                                        ? Component.translatable("voxy.config.general.default")
                                        : Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.cloudDistance = value, s -> s.cloudDistance)
                        .setImpact(OptionImpact.VARIES)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.skyFogDistance"))
                        .setTooltip(Component.translatable("voxy.config.general.skyFogDistance.tooltip"))
                        .setControl(option -> new SliderControl(option, 16, 512, 16,
                                value -> Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.skyFogDistance = value, s -> s.skyFogDistance)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.fogIntensity"))
                        .setTooltip(Component.translatable("voxy.config.general.fogIntensity.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 100, 5,
                                value -> Component.literal(String.format("%.2f", value / 100.0f))))
                        .setBinding((s, value) -> s.fogIntensity = value / 100.0f,
                                s -> (int) (s.fogIntensity * 100))
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.fogDensity"))
                        .setTooltip(Component.translatable("voxy.config.general.fogDensity.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 100, 5,
                                value -> Component.literal(String.format("%.2f", value / 100.0f))))
                        .setBinding((s, value) -> s.fogDensity = value / 100.0f,
                                s -> (int) (s.fogDensity * 100))
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.general.fogDistancePercent"))
                        .setTooltip(Component.translatable("voxy.config.general.fogDistancePercent.tooltip"))
                        .setControl(option -> new SliderControl(option, 5, 200, 5,
                                value -> Component.literal(value + "%")))
                        .setBinding((s, value) -> s.fogDistancePercent = value,
                                s -> s.fogDistancePercent)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.cull.lodFalloff"))
                        .setTooltip(Component.translatable("voxy.config.cull.lodFalloff.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 8, 1,
                                value -> value == 0
                                        ? Component.translatable("voxy.config.cull.off")
                                        : Component.translatable("voxy.config.cull.lodFalloff.levels",
                                        String.format(Locale.ROOT, "%.2f", value * 0.25f))))
                        .setBinding((s, value) -> s.lodDistanceFalloff = value, s -> s.lodDistanceFalloff)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.cull.hiddenCoarsen"))
                        .setTooltip(Component.translatable("voxy.config.cull.hiddenCoarsen.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 3, 1,
                                value -> Component.translatable("voxy.config.cull.hiddenCoarsen." + value)))
                        .setBinding((s, value) -> s.hiddenLodCoarsening = value, s -> s.hiddenLodCoarsening)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .build());

        //Low VRAM / weaker hardware. Budget steps above what this GPU can hold (or the renderer can address) are not offered
        final int[] budgetSteps = VramBudget.selectableBudgetStepsMb();
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.preset"))
                        .setTooltip(Component.translatable("voxy.config.preset.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 2, 1,
                                value -> Component.translatable("voxy.config.preset." + value)))
                        .setBinding((s, value) -> {
                            if (value != VoxyConfig.PRESET_CUSTOM) s.applyPreset(value);
                        }, VoxyConfig::getMatchingPreset)
                        .setImpact(OptionImpact.HIGH)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.lodMemory"))
                        .setTooltip(Component.translatable("voxy.config.lodMemory.tooltip",
                                Long.toString(VramBudget.maxBudgetBytes() / (1024 * 1024))))
                        .setControl(option -> new SliderControl(option, 0, budgetSteps.length - 1, 1,
                                value -> value == 0
                                        ? Component.translatable("voxy.config.lodMemory.auto")
                                        : Component.literal(budgetSteps[value] + " MB")))
                        .setBinding((s, value) -> s.lodMemoryBudgetMb = budgetSteps[value],
                                s -> budgetStepIndex(budgetSteps, s.lodMemoryBudgetMb))
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                //1.47.4 (M1): heap for idle LOD sections; applies when a world opens
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.sectionCache"))
                        .setTooltip(Component.translatable("voxy.config.sectionCache.tooltip",
                                Long.toString(me.cortex.voxy.common.world.WorldEngine.defaultSectionCacheSize()
                                        * me.cortex.voxy.common.world.WorldEngine.SECTION_BYTES >> 20)))
                        .setControl(option -> new SliderControl(option, 0, SECTION_CACHE_STEPS_MB.length - 1, 1,
                                value -> value == 0
                                        ? Component.translatable("voxy.config.lodMemory.auto")
                                        : Component.literal(SECTION_CACHE_STEPS_MB[value] + " MB")))
                        .setBinding((s, value) -> s.sectionCacheMb = SECTION_CACHE_STEPS_MB[value],
                                s -> budgetStepIndex(SECTION_CACHE_STEPS_MB, s.sectionCacheMb))
                        .setImpact(OptionImpact.LOW)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.blacklist.enabled"))
                        .setTooltip(Component.translatable("voxy.config.blacklist.enabled.tooltip",
                                storage.lodBlacklist == null ? 0 : storage.lodBlacklist.size()))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.lodBlacklistEnabled = value;
                            LodBlockBlacklist.invalidate();
                        }, s -> s.lodBlacklistEnabled)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        return page("voxy.config.rendering", groups);
    }

    private static OptionPage compatibilityPage(VoxyConfig storage) {
        List<OptionGroup> groups = new ArrayList<>();
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.impersonateDh"))
                        .setTooltip(Component.translatable("voxy.config.compat.impersonateDh.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.impersonateDistantHorizons = value;
                            try {
                                IrisUtil.reload();
                            } catch (Throwable ignored) {
                            }
                        },
                                s -> s.impersonateDistantHorizons)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.packLeaves"))
                        .setTooltip(Component.translatable("voxy.config.compat.packLeaves.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.applyResourcePackLeaves = value;
                            me.cortex.voxy.client.core.model.LodTintCache.clear();
                            me.cortex.voxy.client.compat.polytone.PolytoneFoliageCompat.clear();
                            me.cortex.voxy.client.core.model.bakery.SoftwareModelTextureBakery.invalidateAtlasSnapshot();
                        }, s -> s.applyResourcePackLeaves)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.bathymetry"))
                        .setTooltip(Component.translatable("voxy.config.compat.bathymetry.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.bathymetryCompatibility = value, s -> s.bathymetryCompatibility)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.environmentalWater"))
                        .setTooltip(Component.translatable("voxy.config.compat.environmentalWater.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.environmentalWaterCompatibility = value;
                            me.cortex.voxy.client.core.model.LodTintCache.clear();//water colours are re-sampled
                        }, s -> s.environmentalWaterCompatibility)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.twigs"))
                        .setTooltip(Component.translatable("voxy.config.compat.twigs.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.twigsCompatibility = value, s -> s.twigsCompatibility)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.lodShaderExtensions"))
                        .setTooltip(Component.translatable("voxy.config.compat.lodShaderExtensions.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.lodShaderExtensions = value, s -> s.lodShaderExtensions)
                        .setImpact(OptionImpact.MEDIUM)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.lodExtDualSource"))
                        .setTooltip(Component.translatable("voxy.config.compat.lodExtDualSource.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.lodExtDualSource = value, s -> s.lodExtDualSource)
                        .setImpact(OptionImpact.LOW)
                        .setFlags(OptionFlag.REQUIRES_RENDERER_RELOAD)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.lodWaterBlend"))
                        .setTooltip(Component.translatable("voxy.config.compat.lodWaterBlend.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.lodWaterBlend = value, s -> s.lodWaterBlend)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.compat.lodAnimationRefresh"))
                        .setTooltip(Component.translatable("voxy.config.compat.lodAnimationRefresh.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 2, 1,
                                value -> Component.translatable("voxy.config.compat.lodAnimationRefresh." + value)))
                        .setBinding((s, value) -> s.lodAnimationRefresh = value, s -> s.lodAnimationRefresh)
                        .setImpact(OptionImpact.MEDIUM)
                        .build())
                .build());

        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.compat.beacons"))
                        .setTooltip(Component.translatable("voxy.config.compat.beacons.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.distantBeacons = value, s -> s.distantBeacons)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.compat.beaconDistance"))
                        .setTooltip(Component.translatable("voxy.config.compat.distance.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, 512, 8,
                                VoxyConfigScreenPages::formatCompatDistance))
                        .setBinding((s, value) -> s.distantBeaconMaxChunks = value,
                                s -> s.distantBeaconMaxChunks)
                        .setImpact(OptionImpact.LOW)
                        .build())
                .build());

        if (net.minecraftforge.fml.ModList.get().isLoaded("create")) {
            groups.add(OptionGroup.createBuilder()
                    .add(createToggle(storage, "voxy.config.compat.createContraptions",
                            value -> storage.distantContraptions = value,
                            () -> storage.distantContraptions))
                    .add(createDistance(storage, "voxy.config.compat.createContraptionDistance",
                            value -> storage.distantContraptionMaxChunks = value,
                            () -> storage.distantContraptionMaxChunks))
                    .add(createToggle(storage, "voxy.config.compat.createKinetics",
                            value -> storage.distantKinetics = value,
                            () -> storage.distantKinetics))
                    .add(createDistance(storage, "voxy.config.compat.createKineticDistance",
                            value -> storage.distantKineticMaxChunks = value,
                            () -> storage.distantKineticMaxChunks))
                    .add(createToggle(storage, "voxy.config.compat.createTrains",
                            value -> storage.distantTrains = value,
                            () -> storage.distantTrains))
                    .add(createDistance(storage, "voxy.config.compat.createTrainDistance",
                            value -> storage.distantTrainMaxChunks = value,
                            () -> storage.distantTrainMaxChunks))
                    .add(createToggle(storage, "voxy.config.compat.createTracks",
                            value -> storage.distantTracks = value,
                            () -> storage.distantTracks))
                    .add(createDistance(storage, "voxy.config.compat.createTrackDistance",
                            value -> storage.distantTrackMaxChunks = value,
                            () -> storage.distantTrackMaxChunks))
                    .build());
        }
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.distantgen.enabled"))
                        .setTooltip(Component.translatable("voxy.config.distantgen.enabled.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.distantGeneration = value, s -> s.distantGeneration)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.distantgen.radius"))
                        .setTooltip(Component.translatable("voxy.config.distantgen.radius.tooltip"))
                        .setControl(option -> new SliderControl(option, 0, VoxyConfig.MAX_DISTANT_GENERATION_RADIUS, 32,
                                value -> value == 0
                                        ? Component.translatable("voxy.config.compat.lodDistance")
                                        : Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.distantGenerationRadius = value, s -> s.distantGenerationRadius)
                        .setImpact(OptionImpact.MEDIUM)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.distantgen.concurrency"))
                        .setTooltip(Component.translatable("voxy.config.distantgen.concurrency.tooltip"))
                        .setControl(option -> new SliderControl(option, 1, 64, 1,
                                value -> Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> s.distantGenerationConcurrency = value, s -> s.distantGenerationConcurrency)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.distantgen.hud"))
                        .setTooltip(Component.translatable("voxy.config.distantgen.hud.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> s.distantGenerationHud = value, s -> s.distantGenerationHud)
                        .build())
                .build());

        if (me.cortex.voxy.client.compat.xaero.XaeroWorldMapSync.isWorldMapLoaded()) {
            groups.add(OptionGroup.createBuilder()
                    .add(OptionImpl.createBuilder(boolean.class, storage)
                            .setName(Component.translatable("voxy.config.compat.xaeroMapSync"))
                            .setTooltip(Component.translatable("voxy.config.compat.xaeroMapSync.tooltip"))
                            .setControl(TickBoxControl::new)
                            .setBinding((s, value) -> s.xaeroMapSync = value, s -> s.xaeroMapSync)
                            .setImpact(OptionImpact.LOW)
                            .build())
                    .build());
        }

        // Extended Chunk Request (formerly its own page), kept last on this page
        groups.add(OptionGroup.createBuilder()
                .add(OptionImpl.createBuilder(boolean.class, storage)
                        .setName(Component.translatable("voxy.config.fakesight.enabled"))
                        .setTooltip(Component.translatable("voxy.config.fakesight.enabled.tooltip"))
                        .setControl(TickBoxControl::new)
                        .setBinding((s, value) -> {
                            s.enableExtendedRequestDistance = value;
                            if (Minecraft.getInstance().getConnection() != null) {
                                Minecraft.getInstance().options.broadcastOptions();
                            }
                        }, s -> s.enableExtendedRequestDistance)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .add(OptionImpl.createBuilder(int.class, storage)
                        .setName(Component.translatable("voxy.config.fakesight.distance"))
                        .setTooltip(Component.translatable("voxy.config.fakesight.distance.tooltip"))
                        .setControl(option -> new SliderControl(option, 8, 48, 1,
                                value -> Component.literal(Integer.toString(value))))
                        .setBinding((s, value) -> {
                            s.requestDistance = value;
                            if (Minecraft.getInstance().getConnection() != null) {
                                Minecraft.getInstance().options.broadcastOptions();
                            }
                        }, VoxyConfig::getRequestDistance)
                        .setImpact(OptionImpact.HIGH)
                        .build())
                .build());
        return page("voxy.config.compat", groups);
    }

    private static OptionImpl<VoxyConfig, Boolean> createToggle(VoxyConfig storage, String key,
                                                                  java.util.function.Consumer<Boolean> setter,
                                                                  java.util.function.Supplier<Boolean> getter) {
        return OptionImpl.createBuilder(boolean.class, storage)
                .setName(Component.translatable(key))
                .setTooltip(Component.translatable(key + ".tooltip"))
                .setControl(TickBoxControl::new)
                .setBinding((s, value) -> setter.accept(value), s -> getter.get())
                .setImpact(OptionImpact.MEDIUM)
                .build();
    }

    private static OptionImpl<VoxyConfig, Integer> createDistance(VoxyConfig storage, String key,
                                                                    java.util.function.IntConsumer setter,
                                                                    java.util.function.IntSupplier getter) {
        return OptionImpl.createBuilder(int.class, storage)
                .setName(Component.translatable(key))
                .setTooltip(Component.translatable("voxy.config.compat.distance.tooltip"))
                .setControl(option -> new SliderControl(option, 0, 512, 8,
                        VoxyConfigScreenPages::formatCompatDistance))
                .setBinding((s, value) -> setter.accept(value), s -> getter.getAsInt())
                .setImpact(OptionImpact.MEDIUM)
                .build();
    }

    private static Component formatCompatDistance(int value) {
        return value == 0
                ? Component.translatable("voxy.config.compat.lodDistance")
                : Component.literal(Integer.toString(value));
    }

    //0 = automatic; 512 MB is the 2048 sections of NeoVoxy 1.47.3 and upstream
    private static final int[] SECTION_CACHE_STEPS_MB = {0, 32, 64, 128, 256, 512, 1024};

    private static int budgetStepIndex(int[] steps, int mb) {
        if (mb <= 0 || steps.length < 2) return 0;
        int best = 1;
        for (int i = 1; i < steps.length; i++) {
            if (Math.abs(steps[i] - mb) < Math.abs(steps[best] - mb)) best = i;
        }
        return best;
    }

    private static OptionPage page(String key, List<OptionGroup> groups) {
        return new OptionPage(Component.translatable(key), ImmutableList.copyOf(groups));
    }

    private static void reloadActiveRenderer() {
        try {
            Minecraft minecraft = Minecraft.getInstance();
            var holder = (IGetVoxyRenderSystem) minecraft.levelRenderer;
            if (holder != null && minecraft.level != null && VoxyConfig.CONFIG.isRenderingEnabled()) {
                holder.voxy$shutdownRenderer();
                holder.voxy$createRenderer();
            }
        } catch (Throwable ignored) {
        }
        try {
            IrisUtil.reload();
        } catch (Throwable ignored) {
        }
    }

}
