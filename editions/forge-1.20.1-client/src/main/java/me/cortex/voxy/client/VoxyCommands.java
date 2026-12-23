package me.cortex.voxy.client;

import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.common.DebugUtils;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.importers.DHImporter;
import me.cortex.voxy.commonImpl.importers.WorldImporter;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;


public class VoxyCommands {

        public static LiteralArgumentBuilder<CommandSourceStack> register() {
        var imports = LiteralArgumentBuilder.<CommandSourceStack>literal("import")
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("world")
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("world_name", StringArgumentType.string())
                    .suggests((SuggestionProvider<CommandSourceStack>)VoxyCommands::importWorldSuggester)
                    .executes(VoxyCommands::importWorld)))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("bobby")
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("world_name", StringArgumentType.string())
                    .suggests((SuggestionProvider<CommandSourceStack>)VoxyCommands::importBobbySuggester)
                    .executes(VoxyCommands::importBobby)))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("raw")
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("path", StringArgumentType.string())
                    .executes(VoxyCommands::importRaw)))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("zip")
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("zipPath", StringArgumentType.string())
                    .executes(VoxyCommands::importZip)
                    .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("innerPath", StringArgumentType.string())
                        .executes(VoxyCommands::importZip))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("current")
                .executes(VoxyCommands::importCurrentWorldIn))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("cancel")
                .executes(VoxyCommands::cancelImport));

        if (DHImporter.HasRequiredLibraries) {
            imports = imports
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("distant_horizons")
                    .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("sqlDbPath", StringArgumentType.string())
                        .executes(VoxyCommands::importDistantHorizons)));
        }

        var debug = LiteralArgumentBuilder.<CommandSourceStack>literal("debug")
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("verifyTLNChildMask")
                .executes(ctx->verifyTLNs((CommandContext<CommandSourceStack>)ctx, false))
                .then(RequiredArgumentBuilder.<CommandSourceStack, Boolean>argument("attemptRepair", BoolArgumentType.bool())
                    .executes(ctx->verifyTLNs((CommandContext<CommandSourceStack>)ctx, BoolArgumentType.getBool((CommandContext<CommandSourceStack>)ctx, "attemptRepair"))))
            )
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("perf")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("normal").executes(ctx -> setPerfMode(0, "normal")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("hideleaves").executes(ctx -> setPerfMode(1, "leaf cards hidden")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("flatleaves").executes(ctx -> setPerfMode(2, "leaf cards flat (no texture/cutout)")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("stats").executes(ctx -> enableStats())))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("remesh")
                .executes(VoxyCommands::debugRemesh))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("dumpatlas")
                .executes(VoxyCommands::debugDumpAtlas))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("bathymetry")
                .executes(ctx -> debugBathymetry()))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("mipper").then(LiteralArgumentBuilder.<CommandSourceStack>literal("shoreline")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("on").executes(ctx -> setShorelineFix(true)))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("off").executes(ctx -> setShorelineFix(false)))))
            //Vanilla-to-LOD handoff diagnostics (docs/LOD-HANDOFF-PLAN-1.20.1.md)
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("view")
                .executes(ctx -> debugView(null))
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("mode", StringArgumentType.word())
                    .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(me.cortex.voxy.client.diag.DiagState.VIEW_NAMES, builder))
                    .executes(ctx -> debugView(StringArgumentType.getString(ctx, "mode")))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("probe")
                .executes(ctx -> debugProbe()))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("composite")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("view").executes(ctx -> {
                    me.cortex.voxy.client.diag.CompositeDebug.view = !me.cortex.voxy.client.diag.CompositeDebug.view;
                    Minecraft.getInstance().gui.getChat().addMessage(Component.literal(me.cortex.voxy.client.diag.CompositeDebug.view
                            ? "Voxy composite view on (LOD refresh rate composite): red = rejected behind vanilla, yellow = alpha < 1, cyan = depth off by more than the bias"
                            : "Voxy composite view off"));
                    return 0;
                }))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("bias")
                    .executes(ctx -> {
                        me.cortex.voxy.client.diag.CompositeDebug.biasOverride = -1.0f;
                        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy handoff depth bias reset to default (0.1 blocks)"));
                        return 0;
                    })
                    .then(RequiredArgumentBuilder.<CommandSourceStack, Float>argument("blocks", com.mojang.brigadier.arguments.FloatArgumentType.floatArg(0.0f, 16.0f))
                        .executes(ctx -> {
                            float blocks = com.mojang.brigadier.arguments.FloatArgumentType.getFloat(ctx, "blocks");
                            me.cortex.voxy.client.diag.CompositeDebug.biasOverride = blocks;
                            Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy handoff depth bias set to " + blocks + " blocks (no argument resets)"));
                            return 0;
                        }))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("glerrors").executes(ctx -> {
                me.cortex.voxy.client.diag.GlErrorCounter.toggle();
                return 0;
            }))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("handoff")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("compare").executes(ctx -> {
                    me.cortex.voxy.client.diag.CompositeDebug.startCompare();
                    return 0;
                })))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("ext")
                .executes(ctx -> {
                    for (String line : me.cortex.voxy.client.api.ext.LodShaderExtensions.describe().split("\n")) {
                        Minecraft.getInstance().gui.getChat().addMessage(Component.literal(line));
                    }
                    return 0;
                }))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("depthcheck")
                .executes(ctx -> {
                    me.cortex.voxy.client.diag.DepthCheck.request("", null);
                    return 0;
                }))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("handoffscan")
                .executes(ctx -> debugHandoffScan(4))
                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("step", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 16))
                    .executes(ctx -> debugHandoffScan(com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "step")))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("record")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("start").executes(ctx -> debugRecord(true)))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("stop").executes(ctx -> debugRecord(false))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("suite")
                .executes(ctx -> debugSuite(10))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("stop").executes(ctx -> {
                    me.cortex.voxy.client.diag.DiagSuite.stop();
                    return 0;
                }))
                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("settleSeconds", com.mojang.brigadier.arguments.IntegerArgumentType.integer(2, 120))
                    .executes(ctx -> debugSuite(com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "settleSeconds")))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("culling")
                .executes(ctx -> setCulling(null))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("normal").executes(ctx -> setCulling("normal")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("nohiz").executes(ctx -> setCulling("nohiz")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("noraster").executes(ctx -> setCulling("noraster")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("nochunkmask").executes(ctx -> setCulling("nochunkmask")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("reuseoff").executes(ctx -> setCulling("reuseoff")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("none").executes(ctx -> setCulling("none")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("hizold").executes(ctx -> setCulling("hizold"))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("census")
                .executes(ctx -> {
                    for (String line : me.cortex.voxy.client.diag.QuadCensus.describe().split("\\R")) {
                        Minecraft.getInstance().gui.getChat().addMessage(Component.literal(line));
                    }
                    return 0;
                })
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("reset").executes(ctx -> {
                    me.cortex.voxy.client.diag.QuadCensus.reset();
                    Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy quad census reset (counts what is meshed from now on; /voxy reload re-meshes everything)"));
                    return 0;
                })))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("gpubench")
                .executes(ctx -> {
                    me.cortex.voxy.client.diag.GpuBench.start(2);
                    return 0;
                })
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("stop").executes(ctx -> {
                    me.cortex.voxy.client.diag.GpuBench.stop();
                    return 0;
                }))
                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("cycles", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 10))
                    .executes(ctx -> {
                        me.cortex.voxy.client.diag.GpuBench.start(com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "cycles"));
                        return 0;
                    })))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("hizbench")
                .executes(ctx -> {
                    me.cortex.voxy.client.diag.HizBench.start(3);
                    return 0;
                })
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("stop").executes(ctx -> {
                    me.cortex.voxy.client.diag.HizBench.stop();
                    return 0;
                }))
                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("cycles", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 10))
                    .executes(ctx -> {
                        me.cortex.voxy.client.diag.HizBench.start(com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(ctx, "cycles"));
                        return 0;
                    })));

        return LiteralArgumentBuilder.<CommandSourceStack>literal("voxy")//.requires((ctx)-> VoxyCommon.getInstance() != null)
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("reload")
                .executes(VoxyCommands::reloadInstance))
            .then(imports)
            .then(debug)
            .then(chunkGenCommand("chunkgen"))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("preset")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("lowend")
                    .executes(ctx -> applyPreset(me.cortex.voxy.client.config.VoxyConfig.PRESET_LOW_END, "low-end")))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("standard")
                    .executes(ctx -> applyPreset(me.cortex.voxy.client.config.VoxyConfig.PRESET_STANDARD, "standard"))))
            .then(chunkGenCommand("distantgen"))//Name before 1.37
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("blacklist")
                .executes(ctx -> blacklistList())
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("add")
                    .executes(ctx -> blacklistAdd(null))
                    .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("block", StringArgumentType.greedyString())
                        .suggests((SuggestionProvider<CommandSourceStack>) VoxyCommands::blockIdSuggester)
                        .executes(ctx -> blacklistAdd(StringArgumentType.getString(ctx, "block")))))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("remove")
                    .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("block", StringArgumentType.greedyString())
                        .suggests((ctx, builder) -> SharedSuggestionProvider.suggest(
                                me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodBlacklist, builder))
                        .executes(ctx -> blacklistRemove(StringArgumentType.getString(ctx, "block")))))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("list")
                    .executes(ctx -> blacklistList()))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("clear")
                    .executes(ctx -> blacklistClear()))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("on")
                    .executes(ctx -> blacklistToggle(true)))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("off")
                    .executes(ctx -> blacklistToggle(false))))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("mapsync")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("status")
                    .executes(ctx -> mapSyncStatus()))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("reset")
                    .executes(ctx -> mapSyncReset())));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> chunkGenCommand(String name) {
        return LiteralArgumentBuilder.<CommandSourceStack>literal(name)
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("status")
                .executes(ctx -> distantGenStatus()))
            .then(LiteralArgumentBuilder.<CommandSourceStack>literal("reset")
                .executes(ctx -> distantGenReset()));
    }

    // ---- LOD block blacklist ----

    private static CompletableFuture<Suggestions> blockIdSuggester(CommandContext<CommandSourceStack> ctx, SuggestionsBuilder builder) {
        var ids = new java.util.ArrayList<String>();
        for (var id : net.minecraft.core.registries.BuiltInRegistries.BLOCK.keySet()) {
            ids.add(id.toString());
        }
        return SharedSuggestionProvider.suggest(ids, builder);
    }

    private static void applyBlacklistChange(String message) {
        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        config.save();
        me.cortex.voxy.client.config.LodBlockBlacklist.invalidate();
        // Models are baked once per renderer; rebuild it so the change shows
        var minecraft = Minecraft.getInstance();
        var holder = (IGetVoxyRenderSystem) minecraft.levelRenderer;
        if (holder != null && minecraft.level != null && config.isRenderingEnabled()) {
            holder.voxy$shutdownRenderer();
            holder.voxy$createRenderer();
        }
        minecraft.gui.getChat().addMessage(Component.literal(message));
    }

    private static int blacklistAdd(String raw) {
        String entry;
        if (raw == null) {
            // No id given: the block the player is looking at
            var minecraft = Minecraft.getInstance();
            if (!(minecraft.hitResult instanceof net.minecraft.world.phys.BlockHitResult hit)
                    || hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK || minecraft.level == null) {
                sendErrorToPlayer(Component.literal("Look at a block or give a block id, e.g. /voxy blacklist add modid:block"));
                return 1;
            }
            var block = minecraft.level.getBlockState(hit.getBlockPos()).getBlock();
            entry = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(block).toString();
        } else {
            entry = me.cortex.voxy.client.config.LodBlockBlacklist.normalise(raw);
            if (entry == null) {
                sendErrorToPlayer(Component.literal("Not a block id, mod wildcard or tag: " + raw + " (use modid:block, modid:* or #modid:tag)"));
                return 1;
            }
        }
        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        if (config.lodBlacklist.contains(entry)) {
            sendErrorToPlayer(Component.literal(entry + " is already on the LOD blacklist"));
            return 1;
        }
        //Copy-on-write: other threads (mesher, Xaero map scan) read the list
        var list = new java.util.ArrayList<>(config.lodBlacklist);
        list.add(entry);
        config.lodBlacklist = list;
        applyBlacklistChange("Voxy: added " + entry + " to the LOD blacklist (" + list.size() + " entries)"
                + (me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodBlacklistEnabled ? "" : "; the blacklist is turned off, /voxy blacklist on to apply it"));
        return 0;
    }

    private static int blacklistRemove(String raw) {
        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        var list = new java.util.ArrayList<>(config.lodBlacklist);
        String entry = me.cortex.voxy.client.config.LodBlockBlacklist.normalise(raw);
        if (entry == null || !list.remove(entry)) {
            if (!list.remove(raw.trim())) {
                sendErrorToPlayer(Component.literal(raw + " is not on the LOD blacklist"));
                return 1;
            }
            entry = raw.trim();
        }
        config.lodBlacklist = list;
        applyBlacklistChange("Voxy: removed " + entry + " from the LOD blacklist (" + list.size() + " entries)");
        return 0;
    }

    private static int blacklistList() {
        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        var list = config.lodBlacklist;
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy LOD blacklist ("
                + (config.lodBlacklistEnabled ? "on" : "off") + ", " + list.size() + " entries)"
                + (list.isEmpty() ? ": empty. Add with /voxy blacklist add [modid:block | modid:* | #modid:tag]" : ": " + String.join(", ", list))));
        return 0;
    }

    private static int blacklistClear() {
        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        int removed = config.lodBlacklist.size();
        config.lodBlacklist = new java.util.ArrayList<>();
        applyBlacklistChange("Voxy: cleared the LOD blacklist (" + removed + " entries removed)");
        return 0;
    }

    private static int blacklistToggle(boolean on) {
        me.cortex.voxy.client.config.VoxyConfig.CONFIG.lodBlacklistEnabled = on;
        applyBlacklistChange("Voxy: LOD blacklist " + (on ? "on" : "off"));
        return 0;
    }

    private static int mapSyncStatus() {
        var chat = Minecraft.getInstance().gui.getChat();
        chat.addMessage(Component.literal("Voxy Xaero map sync: "
                + (me.cortex.voxy.client.config.VoxyConfig.CONFIG.xaeroMapSync ? "on" : "off") + ". "
                + me.cortex.voxy.client.compat.xaero.XaeroLodMapWriter.INSTANCE.describe()
                + "; " + me.cortex.voxy.client.compat.xaero.XaeroWorldMapSync.INSTANCE.queuedRegions() + " world-save regions queued"));
        return 0;
    }

    private static int mapSyncReset() {
        me.cortex.voxy.client.compat.xaero.XaeroLodMapWriter.INSTANCE.requestReset();
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy: every LOD will be offered to Xaero's World Map again on the next scan (only missing map tiles are written)"));
        return 0;
    }

    private static int distantGenStatus() {
        var chat = Minecraft.getInstance().gui.getChat();
        if (Minecraft.getInstance().getSingleplayerServer() == null) {
            sendErrorToPlayer(Component.translatable("voxy.distantgen.hud.state.singleplayer_only"));
            return 1;
        }
        var stats = me.cortex.voxy.client.distantgen.DistantLodGenerator.INSTANCE.snapshot();
        chat.addMessage(Component.literal("NeoVoxy chunk generation: " + stats.state().name().toLowerCase(Locale.ROOT)
                + ", generating " + stats.generating()
                + String.format(Locale.ROOT, ", %.1f CPS", stats.chunksPerSecond())
                + String.format(Locale.ROOT, ", %,d / %,d chunks", stats.done(), stats.total())
                + ", ETA " + me.cortex.voxy.client.distantgen.DistantLodGenerator.formatEta(stats.etaSeconds())
                + String.format(Locale.ROOT, ", %,d this session", stats.sessionChunks())));
        return 0;
    }

    private static int distantGenReset() {
        if (Minecraft.getInstance().getSingleplayerServer() == null) {
            sendErrorToPlayer(Component.translatable("voxy.distantgen.hud.state.singleplayer_only"));
            return 1;
        }
        me.cortex.voxy.client.distantgen.DistantLodGenerator.INSTANCE.requestReset();
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy: NeoVoxy chunk generation progress for this dimension will be reset; chunks are walked again"));
        return 0;
    }

    private static int reloadInstance(CommandContext<CommandSourceStack> ctx) {
        if (!reloadInstance()) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        return 0;
    }

    public static boolean reloadInstance() {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) return false;
        var wr = Minecraft.getInstance().levelRenderer;
        if (wr!=null) {
            ((IGetVoxyRenderSystem)wr).voxy$shutdownRenderer();
        }

        VoxyCommon.shutdownInstance();
        System.gc();
        VoxyCommon.createInstance();

        var r = Minecraft.getInstance().levelRenderer;
        if (r != null) r.allChanged();
        return true;
    }

    /** Read by the LOD scene uniforms every frame (debug only). */
    public static volatile float perfDebugMode = 0;

    private static int setPerfMode(int mode, String label) {
        perfDebugMode = mode;
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy perf mode: " + label + " (compare the F3 RO / Voxy GPU time)"));
        return 0;
    }

    //Isolates which culling stage hides LODs (e.g. holes at high zoom). HiZ/raster changes rebuild the renderer.
    private static int setCulling(String mode) {
        if (mode == null) {
            Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy culling: "
                    + me.cortex.voxy.client.core.rendering.CullingDebug.describe()
                    + " (options: normal, nohiz, noraster, nochunkmask, reuseoff, none, hizold)"));
            return 0;
        }
        boolean hiz = me.cortex.voxy.client.core.rendering.CullingDebug.disableHiz;
        boolean raster = me.cortex.voxy.client.core.rendering.CullingDebug.disableRasterCull;
        boolean windowDepth = me.cortex.voxy.client.core.rendering.CullingDebug.hizWindowDepth;
        boolean newWindowDepth = !mode.equals("hizold");
        me.cortex.voxy.client.core.rendering.CullingDebug.hizWindowDepth = newWindowDepth;
        boolean newHiz = mode.equals("nohiz") || mode.equals("none");
        boolean newRaster = mode.equals("noraster") || mode.equals("none");
        me.cortex.voxy.client.core.rendering.CullingDebug.disableHiz = newHiz;
        me.cortex.voxy.client.core.rendering.CullingDebug.disableRasterCull = newRaster;
        me.cortex.voxy.client.core.rendering.CullingDebug.disableChunkBoundMask = mode.equals("nochunkmask") || mode.equals("none");
        me.cortex.voxy.client.core.rendering.CullingDebug.disableCullingReuse = mode.equals("reuseoff") || mode.equals("none");
        if (hiz != newHiz || raster != newRaster || windowDepth != newWindowDepth) {
            //Compiled into the traversal / cmdgen shaders: rebuild only the shader pipeline so loaded LOD geometry and
            // node residency stay as they are (a whole renderer rebuild would make this a cold-start test)
            var rs = currentRenderSystem();
            if (rs != null) rs.rebuildShaderPipeline();
        }
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy culling: "
                + me.cortex.voxy.client.core.rendering.CullingDebug.describe() + " (debug only, resets on restart)"));
        return 0;
    }

    private static int applyPreset(int preset, String label) {
        var config = me.cortex.voxy.client.config.VoxyConfig.CONFIG;
        config.applyPreset(preset);
        config.save();
        var wr = Minecraft.getInstance().levelRenderer;
        if (wr != null) {
            var holder = (IGetVoxyRenderSystem) wr;
            holder.voxy$shutdownRenderer();
            holder.voxy$createRenderer();
        }
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy: applied the " + label
                + " preset (render precision, LOD distance, leaf mode, falloff, hidden LOD coarsening, render pressure)"));
        return 0;
    }

    private static int enableStats() {
        RenderStatistics.enabled = true;
        var wr = Minecraft.getInstance().levelRenderer;
        if (wr != null) wr.allChanged();//Statistics are compiled into cmdgen; rebuild the renderer
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy: per-LOD quad counts (QC) now in F3 after the renderer rebuilds"));
        return 0;
    }

    private static me.cortex.voxy.client.core.VoxyRenderSystem currentRenderSystem() {
        var wr = Minecraft.getInstance().levelRenderer;
        return wr == null ? null : ((IGetVoxyRenderSystem)wr).voxy$getRenderSystem();
    }

    private static int debugView(String name) {
        if (name == null) {
            Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy view: "
                    + me.cortex.voxy.client.diag.DiagState.VIEW_NAMES[me.cortex.voxy.client.diag.DiagState.view]
                    + " (normal, lod = colour by LOD level, light = stored light (red block, green sky, blue none),"
                    + " guard = handoff pixels without LOD colour in red, fullbright = ignore stored light)"));
            return 0;
        }
        int view = me.cortex.voxy.client.diag.DiagState.viewByName(name);
        if (view < 0) {
            sendErrorToPlayer(Component.literal("Unknown view " + name));
            return 1;
        }
        int guard = me.cortex.voxy.client.diag.DiagState.VIEW_GUARD;
        boolean rebuild = (view == guard) != (me.cortex.voxy.client.diag.DiagState.view == guard);
        me.cortex.voxy.client.diag.DiagState.view = view;
        if (rebuild) {
            var rs = currentRenderSystem();
            if (rs != null) rs.rebuildShaderPipeline();//guard view is compiled into ssao.comp
        }
        boolean fade = me.cortex.voxy.client.core.rendering.LodBoundaryFade.getDistances().enabled();
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy view: " + name
                + (fade ? "" : " (circular LOD transition is off: LOD pixels only show past the render distance)")));
        return 0;
    }

    private static int debugProbe() {
        var rs = currentRenderSystem();
        if (rs == null) {
            sendErrorToPlayer(Component.literal("No active Voxy render system"));
            return 1;
        }
        me.cortex.voxy.client.diag.HandoffDiagnostics.probe(rs);
        return 0;
    }

    private static int debugHandoffScan(int step) {
        var rs = currentRenderSystem();
        if (rs == null) {
            sendErrorToPlayer(Component.literal("No active Voxy render system"));
            return 1;
        }
        me.cortex.voxy.client.diag.HandoffDiagnostics.scan(rs, step, "manual", summary -> {
            if (summary == null) {
                sendErrorToPlayer(Component.literal("handoffscan failed, see log"));
                return;
            }
            try {
                for (String line : java.nio.file.Files.readAllLines(summary)) {
                    Minecraft.getInstance().gui.getChat().addMessage(Component.literal(line));
                }
            } catch (Exception ignored) {
            }
        });
        return 0;
    }

    private static int debugRecord(boolean start) {
        var chat = Minecraft.getInstance().gui.getChat();
        if (start) {
            var file = me.cortex.voxy.client.diag.DiagRecorder.start("manual");
            chat.addMessage(Component.literal(file == null ? "Voxy: could not start recording (see latest.log)"
                    : "Voxy: recording F3 every second to logs/voxy-diag/" + file.getFileName()));
        } else {
            var file = me.cortex.voxy.client.diag.DiagRecorder.stop();
            chat.addMessage(Component.literal(file == null ? "Voxy: not recording" : "Voxy: recording saved to logs/voxy-diag/" + file.getFileName()));
        }
        return 0;
    }

    private static int debugSuite(int settleSeconds) {
        if (currentRenderSystem() == null) {
            sendErrorToPlayer(Component.literal("No active Voxy render system"));
            return 1;
        }
        me.cortex.voxy.client.diag.DiagSuite.start(settleSeconds);
        return 0;
    }

    private static int setShorelineFix(boolean on) {
        me.cortex.voxy.common.world.other.Mipper.shorelineFix = on;
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy mipper shoreline fix " + (on ? "on" : "off")
                + " (newly built LODs only, not saved; /voxy debug remesh does not rebuild LOD data)"));
        return 0;
    }

    private static int debugBathymetry() {
        var rs = currentRenderSystem();
        if (rs == null) {
            sendErrorToPlayer(Component.literal("No active Voxy render system"));
            return 1;
        }
        me.cortex.voxy.client.compat.bathymetry.BathymetryParityCheck.run(rs);
        return 0;
    }

    private static int debugRemesh(CommandContext<CommandSourceStack> ctx) {
        var rs = currentRenderSystem();
        if (rs == null) {
            sendErrorToPlayer(Component.literal("No active Voxy render system"));
            return 1;
        }
        int count = rs.debugRemeshAll();
        Logger.info("Debug remesh requested for " + count + " sections");
        Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy: remesh requested for " + count + " sections (models kept)"));
        return 0;
    }

    private static int debugDumpAtlas(CommandContext<CommandSourceStack> ctx) {
        var rs = currentRenderSystem();
        if (rs == null) {
            sendErrorToPlayer(Component.literal("No active Voxy render system"));
            return 1;
        }
        Path dir = Minecraft.getInstance().gameDirectory.toPath().resolve("voxy_debug").resolve(String.valueOf(System.currentTimeMillis()));
        try {
            String summary = rs.debugDumpModels(dir);
            Logger.info("Voxy atlas dump to " + dir + ": " + summary);
            Minecraft.getInstance().gui.getChat().addMessage(Component.literal("Voxy: dumped to " + dir + " - " + summary));
        } catch (Exception e) {
            Logger.error("Voxy atlas dump failed", e);
            sendErrorToPlayer(Component.literal("Voxy atlas dump failed: " + e));
            return 1;
        }
        return 0;
    }

    private static int verifyTLNs(CommandContext<CommandSourceStack> ctx, boolean attemptRepair) {
        var instance = VoxyCommon.getInstance();
        if (instance == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        if (Minecraft.getInstance().level == null) {
            throw new IllegalStateException("How you even do this");
        }
        DebugUtils.verifyAllTopLevelNodes(WorldIdentifier.ofEngine(Minecraft.getInstance().level), attemptRepair);
        return 0;
    }


    private static int importDistantHorizons(CommandContext<CommandSourceStack> ctx) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        var dbFile = new File(ctx.getArgument("sqlDbPath", String.class));
        if (!dbFile.exists()) {
            return 1;
        }
        if (dbFile.isDirectory()) {
            dbFile = dbFile.toPath().resolve("DistantHorizons.sqlite").toFile();
            if (!dbFile.exists()) {
                return 1;
            }
        }

        File dbFile_ = dbFile;
        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine==null)return 1;
        return instance.getImportManager().makeAndRunIfNone(engine, ()->
                new DHImporter(dbFile_, engine, Minecraft.getInstance().level, instance.getServiceManager(), instance.savingServiceRateLimiter))?0:1;
    }

    private static boolean fileBasedImporter(File directory) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            return false;
        }

        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine==null) return false;
        return instance.getImportManager().makeAndRunIfNone(engine, ()->{
            var importer = new WorldImporter(engine, Minecraft.getInstance().level, instance.getServiceManager(), instance.savingServiceRateLimiter);
            try {
                importer.importRegionDirectoryAsync(directory);
            } catch (RuntimeException e) {
                //The importer already owns a service, shut it down so it doesnt leak into instance shutdown
                importer.shutdown();
                throw e;
            }
            return importer;
        });
    }

    private static int importRaw(CommandContext<CommandSourceStack> ctx) {
        if (VoxyCommon.getInstance() == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        return fileBasedImporter(new File(ctx.getArgument("path", String.class)))?0:1;
    }

    private static int importBobby(CommandContext<CommandSourceStack> ctx) {
        if (VoxyCommon.getInstance() == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var file = new File(".bobby").toPath().resolve(ctx.getArgument("world_name", String.class)).toFile();
        return fileBasedImporter(file)?0:1;
    }

    private static CompletableFuture<Suggestions> importWorldSuggester(CommandContext<CommandSourceStack> ctx, SuggestionsBuilder sb) {
        return fileDirectorySuggester(Minecraft.getInstance().gameDirectory.toPath().resolve("saves"), sb);
    }
    private static CompletableFuture<Suggestions> importBobbySuggester(CommandContext<CommandSourceStack> ctx, SuggestionsBuilder sb) {
        return fileDirectorySuggester(Minecraft.getInstance().gameDirectory.toPath().resolve(".bobby"), sb);
    }

    private static CompletableFuture<Suggestions> fileDirectorySuggester(Path dir, SuggestionsBuilder sb) {
        var str = sb.getRemaining().replace("\\\\", "\\").replace("\\", "/");
        if (str.startsWith("\"")) {
            str = str.substring(1);
        }
        if (str.endsWith("\"")) {
            str = str.substring(0,str.length()-1);
        }
        var remaining = str;
        if (str.contains("/")) {
            int idx = str.lastIndexOf('/');
            remaining = str.substring(idx+1);
            try {
                dir = dir.resolve(str.substring(0, idx));
            } catch (Exception e) {
                return Suggestions.empty();
            }
            str = str.substring(0, idx+1);
        } else {
            str = "";
        }

        //1.47.4: the directory stream is closed (it leaked one OS handle per tab completion)
        try (var listing = Files.list(dir)) {
            var worlds = listing.toList();
            for (var world : worlds) {
                if (!world.toFile().isDirectory()) {
                    continue;
                }
                var wn = world.getFileName().toString();
                if (wn.equals(remaining)) {
                    continue;
                }
                if (SharedSuggestionProvider.matchesSubStr(remaining, wn) || SharedSuggestionProvider.matchesSubStr(remaining, '"'+wn)) {
                    wn = str+wn + "/";
                    sb.suggest(StringArgumentType.escapeIfRequired(wn));
                }
            }
        } catch (IOException e) {}

        return sb.buildFuture();
    }


    private static int importCurrentWorldIn(CommandContext<CommandSourceStack> ctx) {
        if (VoxyCommon.getInstance() == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var localServer = Minecraft.getInstance().getSingleplayerServer();
        if (localServer == null) {
            sendErrorToPlayer(Component.translatable("You must be in single player to use this command"));
            return 1;
        }
        var regionPath = DimensionType.getStorageFolder(Minecraft.getInstance().level.dimension(), localServer.getWorldPath(LevelResource.ROOT)).resolve("region");
        if ((!regionPath.toFile().exists())||!regionPath.toFile().isDirectory()) {
            sendErrorToPlayer(Component.translatable("Cannot find region folder for current dimension"));
            return 1;
        }
        return fileBasedImporter(regionPath.toFile())?0:1;
    }

    private static int importWorld(CommandContext<CommandSourceStack> ctx) {
        if (VoxyCommon.getInstance() == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }

        var name = ctx.getArgument("world_name", String.class);
        var file = new File("saves").toPath().resolve(name);
        name = name.toLowerCase(Locale.ROOT);
        if (name.endsWith("/")) {
            name = name.substring(0, name.length()-1);
        }
        if (file.resolve("level.dat").toFile().exists()) {
            var dimFile = DimensionType.getStorageFolder(Minecraft.getInstance().level.dimension(), file)
                    .resolve("region")
                    .toFile();
            if (!dimFile.isDirectory()) return 1;
            return fileBasedImporter(dimFile)?0:1;
            //We are in a world directory, so import the current dimension we are in
            /*
            for (var dim : new String[]{"overworld", "the_nether", "the_end"}) {//This is so annoying that you cant loop through all the dimensions
                var id = ResourceKey.create(Registries.DIMENSION, Identifier.withDefaultNamespace(dim));
                var dimPath = DimensionType.getStorageFolder(id, file);
                dimPath = dimPath.resolve("region");
                var dimFile = dimPath.toFile();
                if (dimFile.isDirectory()) {//exists and is a directory
                    if (!fileBasedImporter(dimFile)) {
                        Logger.error("Failed to import dimension: " + id);
                    }
                }
            }*/
        } else {
            if (!(name.endsWith("region"))) {
                file = file.resolve("region");
            }
            return fileBasedImporter(file.toFile()) ? 0 : 1;
        }
    }

    private static int importZip(CommandContext<CommandSourceStack> ctx) {
        var zip =  new File(ctx.getArgument("zipPath", String.class));
        var innerDir = "region/";
        try {
            innerDir = ctx.getArgument("innerPath", String.class);
        } catch (Exception e) {}

        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        String finalInnerDir = innerDir;

        var engine = WorldIdentifier.ofEngine(Minecraft.getInstance().level);
        if (engine != null) {
            boolean started = instance.getImportManager().makeAndRunIfNone(engine, () -> {
                var importer = new WorldImporter(engine, Minecraft.getInstance().level, instance.getServiceManager(), instance.savingServiceRateLimiter);
                try {
                    importer.importZippedRegionDirectoryAsync(zip, finalInnerDir);
                } catch (RuntimeException e) {
                    //Bad/unreadable zip, the importer already owns a service so shut it down
                    importer.shutdown();
                    throw e;
                }
                return importer;
            });
            if (!started) {
                sendErrorToPlayer(Component.translatable("Could not start zip import (already importing, or the zip could not be read)"));
            }
            return started ? 0 : 1;
        }
        return 1;
    }

    private static int cancelImport(CommandContext<CommandSourceStack> ctx) {
        var instance = (VoxyClientInstance)VoxyCommon.getInstance();
        if (instance == null) {
            sendErrorToPlayer(Component.translatable("Voxy must be enabled in settings to use this"));
            return 1;
        }
        var world = WorldIdentifier.ofEngineNullable(Minecraft.getInstance().level);
        if (world != null) {
            return instance.getImportManager().cancelImport(world)?0:1;
        }
        return 1;
    }

    private static void sendErrorToPlayer(Component comp) {
        var player = Minecraft.getInstance().player;
        if (player != null) player.displayClientMessage(comp, false);
    }
}
