package com.solarbiscuit.atmosphera.lumis.util;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.compat.voxy.VoxyBridge;
import net.minecraft.client.multiplayer.ClientLevel;

/**
 * 0.13.5: Lumis's LOD rebuild requests and the level being left (integration test IT-6, IT-7; render thread).
 * <p>
 * Every Lumis request for a NeoVoxy renderer rebuild goes through {@link #request}, which stamps the time so the late
 * recolour can keep its distance from the last rebuild. A full rebuild tears down and rebuilds every LOD mesh: the user
 * saw the LODs "reload" every 5-20 s while late emitter colors asked for one after another. 0.13.11: rebuilds asked by
 * others count too (the lib's LOD terrain field asks for one when it starts; lib 0.12.1).
 * <p>
 * {@link #leaving}: the level the client is leaving still renders a frame or two (the disconnect screen), where features
 * that start on their own restarted. 0.13.11: the lib's own record of it ({@link AtmosClient#leaving}), which Lumis
 * duplicated since 0.13.5.
 */
public final class LodRebuilds {
    private static long lastNs = System.nanoTime() - 3_600_000_000_000L;

    private LodRebuilds() {
    }

    /** Kept for the mod constructor; the leave-level record is the lib's since 0.13.11. */
    public static void register() {
    }

    /**
     * Asks NeoVoxy to mesh every loaded LOD section again, so each reports its emitters, and stamps the time. 0.15.9:
     * a remesh in place (lib 0.17.4, NeoVoxy 1.47.2+): the renderer, its geometry and shaders stay, where the full
     * rebuild threw them away about 25 s after every join. NeoVoxy 1.47.3 also asks for the emitter words again then,
     * so states colored after NeoVoxy first met them get their color (before, NeoVoxy kept the neutral word for the
     * whole world and the recolour requests changed nothing). Older NeoVoxy still gets the full rebuild.
     */
    public static void request(String reason) {
        lastNs = System.nanoTime();
        VoxyBridge.requestSectionRemesh(reason);
    }

    /** Nanoseconds since Lumis, or anyone else, last asked for a rebuild. */
    public static long sinceLastNs() {
        return Math.min(System.nanoTime() - lastNs, VoxyBridge.nanosSinceRebuildRequest());
    }

    /** True while {@code level} is the level the client is leaving (it is still shown for a frame or two). */
    public static boolean leaving(ClientLevel level) {
        return AtmosClient.leaving(level);
    }
}
