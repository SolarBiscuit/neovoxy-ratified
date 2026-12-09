package me.cortex.voxy.client.diag;

import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;

/** Client tick hook for the recorder and the automated suite, registered the first time either is used. */
final class DiagTicker {
    private static boolean registered;

    private DiagTicker() {
    }

    static void ensureRegistered() {
        if (registered) return;
        registered = true;
        MinecraftForge.EVENT_BUS.addListener(EventPriority.NORMAL, false, TickEvent.ClientTickEvent.class, DiagTicker::onClientTick);
    }

    private static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.END) return;
        //Each tool on its own: an exception here would otherwise leave the Forge listener as a "Ticking client" crash
        guard("recorder", DiagRecorder::onTick, DiagRecorder::stop);
        guard("suite", DiagSuite::onTick, DiagSuite::stop);
        guard("hizbench", HizBench::onTick, HizBench::stop);
        guard("gpubench", GpuBench::onTick, GpuBench::stop);
    }

    private static void guard(String name, Runnable tick, Runnable stop) {
        try {
            tick.run();
        } catch (Throwable t) {
            me.cortex.voxy.common.Logger.error("Voxy debug " + name + " failed and was stopped", t);
            try {
                stop.run();
            } catch (Throwable ignored) {
            }
        }
    }

    /** True while an automated diagnostic owns the camera/settings (suite or a bench). */
    static boolean busy() {
        return DiagSuite.running() || HizBench.running() || GpuBench.running();
    }
}
