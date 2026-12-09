package me.cortex.voxy.client.distantgen;

import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;
import net.minecraftforge.client.event.RenderGuiEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Bottom-left overlay with NeoVoxy chunk generation rate, progress and ETA, plus the Xaero map sync queue. Hidden with F1 and while F3 is open. */
public final class DistantGenerationHud {
    public static final DistantGenerationHud INSTANCE = new DistantGenerationHud();

    private static final int TITLE_COLOUR = 0xFFC9A8FF;
    private static final int TEXT_COLOUR = 0xFFE0E0E0;
    private static final int BACKGROUND_COLOUR = 0x80000000;

    private DistantGenerationHud() {
    }

    @SubscribeEvent
    public void onRenderGui(RenderGuiEvent.Post event) {
        var config = VoxyConfig.CONFIG;
        if (!config.distantGenerationHud) return;
        var minecraft = Minecraft.getInstance();
        if (minecraft.level == null || minecraft.options.hideGui || minecraft.options.renderDebug) return;

        // Chunk generation is singleplayer only; on servers the HUD only shows the Xaero map sync queue
        boolean generation = config.distantGeneration && minecraft.getSingleplayerServer() != null;
        int mapRegions = config.xaeroMapSync ? me.cortex.voxy.client.compat.xaero.XaeroWorldMapSync.INSTANCE.queuedRegions() : 0;
        int mapChunks = config.xaeroMapSync ? me.cortex.voxy.client.compat.xaero.XaeroLodMapWriter.INSTANCE.queuedChunks() : 0;
        if (!generation && mapRegions == 0 && mapChunks == 0) return;

        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable(generation ? "voxy.distantgen.hud.title" : "voxy.distantgen.hud.mapTitle"));
        if (generation) {
            var stats = DistantLodGenerator.INSTANCE.snapshot();
            switch (stats.state()) {
                case DISABLED, NOT_RUNNING, INGEST_DISABLED -> lines.add(stateLine(stats.state()));
                default -> {
                    lines.add(Component.translatable("voxy.distantgen.hud.rate",
                            stats.generating(), String.format(Locale.ROOT, "%.1f", stats.chunksPerSecond())));
                    double percent = stats.total() == 0 ? 100.0 : stats.done() * 100.0 / stats.total();
                    lines.add(Component.translatable("voxy.distantgen.hud.progress",
                            String.format(Locale.ROOT, "%,d", stats.done()),
                            String.format(Locale.ROOT, "%,d", stats.total()),
                            String.format(Locale.ROOT, "%.1f", percent)));
                    lines.add(Component.translatable("voxy.distantgen.hud.eta",
                            DistantLodGenerator.formatEta(stats.etaSeconds())));
                    if (stats.state() != DistantLodGenerator.State.RUNNING) {
                        lines.add(stateLine(stats.state()));
                    }
                }
            }
        }
        if (mapChunks > 0) {
            lines.add(Component.translatable("voxy.distantgen.hud.xaeroLod", String.format(Locale.ROOT, "%,d", mapChunks)));
        }
        if (mapRegions > 0) {
            lines.add(Component.translatable("voxy.distantgen.hud.xaero", mapRegions));
        }

        var font = minecraft.font;
        var graphics = event.getGuiGraphics();
        int width = 0;
        for (var line : lines) {
            width = Math.max(width, font.width(line));
        }
        int lineHeight = font.lineHeight + 1;
        int x = 4;
        int y = event.getWindow().getGuiScaledHeight() - 4 - lines.size() * lineHeight;
        graphics.fill(x - 2, y - 2, x + width + 2, y + lines.size() * lineHeight + 1, BACKGROUND_COLOUR);
        for (int i = 0; i < lines.size(); i++) {
            graphics.drawString(font, lines.get(i), x, y + i * lineHeight, i == 0 ? TITLE_COLOUR : TEXT_COLOUR, true);
        }
    }

    private static Component stateLine(DistantLodGenerator.State state) {
        return Component.translatable("voxy.distantgen.hud.state." + state.name().toLowerCase(Locale.ROOT));
    }
}
