package com.solarbiscuit.atmosphera.lumis.util;

import com.solarbiscuit.atmosphera.lib.client.AtmosClient;
import com.solarbiscuit.atmosphera.lib.compat.voxy.VoxyBridge;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;

import java.lang.ref.WeakReference;

/**
 * 0.13.5: Lumis's LOD rebuild requests and the level being left (integration test IT-6, IT-7; render thread).
 * <p>
 * Every Lumis request for a NeoVoxy renderer rebuild goes through {@link #request}, which stamps the time so the late
 * recolour can keep its distance from the last rebuild. A full rebuild tears down and rebuilds every LOD mesh: the user
 * saw the LODs "reload" every 5-20 s while late emitter colours asked for one after another.
 * <p>
 * {@link #leaving}: the lib's leave-level hook runs before the client drops the level, and frames still render with it
 * (the disconnect screen). Features that start on their own when they find a level restarted there: the colour volume
 * reallocated, chunks were queued and rebuilds were asked of a renderer that was shutting down. The left level is held
 * weakly, so it never keeps a world alive.
 */
public final class LodRebuilds {
    private static long lastNs = System.nanoTime() - 3_600_000_000_000L;
    private static WeakReference<ClientLevel> left = new WeakReference<>(null);

    private LodRebuilds() {
    }

    /** Registers the leave-level hook (mod construction, client). */
    public static void register() {
        AtmosClient.onLeaveLevel(() -> left = new WeakReference<>(Minecraft.getInstance().level));
    }

    /** Asks NeoVoxy for a renderer rebuild and stamps the time. */
    public static void request(String reason) {
        lastNs = System.nanoTime();
        VoxyBridge.requestRendererRebuild(reason);
    }

    /** Nanoseconds since Lumis last asked for a rebuild. */
    public static long sinceLastNs() {
        return System.nanoTime() - lastNs;
    }

    /** True while {@code level} is the level the client is leaving (it is still shown for a frame or two). */
    public static boolean leaving(ClientLevel level) {
        return level != null && level == left.get();
    }
}
