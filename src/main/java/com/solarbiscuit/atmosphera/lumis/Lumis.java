package com.solarbiscuit.atmosphera.lumis;

import com.solarbiscuit.atmosphera.lumis.atmosphere.LightShafts;
import com.solarbiscuit.atmosphera.lumis.lightmap.LightmapGrader;
import com.solarbiscuit.atmosphera.lumis.shadow.SunShadows;
import com.solarbiscuit.atmosphera.lumis.sun.LightFeatures;
import com.solarbiscuit.atmosphera.lumis.sun.SunModel;
import net.minecraft.client.Minecraft;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.GameShuttingDownEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.EventPriority;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod(Lumis.MOD_ID)
public final class Lumis {
    public static final String MOD_ID = "lumis";
    public static final Logger LOGGER = LoggerFactory.getLogger("Lumis");
    /**
     * Set when the game starts shutting down. AtmospheraLib frees every GL object then, but Minecraft keeps ticking
     * while it saves the world, so Lumis stops its GL work (binding the freed textures logged thousands of GL errors).
     */
    public static volatile boolean stopping;

    public Lumis() {
        // 0.14.0 (R-1): coral light is decided by the server, so this part runs on a dedicated server too.
        com.solarbiscuit.atmosphera.lumis.coral.CoralLight.init(
                net.minecraftforge.fml.javafmlmod.FMLJavaModLoadingContext.get().getModEventBus());
        if (FMLEnvironment.dist == Dist.DEDICATED_SERVER) {
            LOGGER.info("Lumis on a dedicated server: only its coral light runs here; everything else is client-side.");
            return;
        }
        addGlowroseScale();
        LumisConfig.register();
        com.solarbiscuit.atmosphera.lumis.coral.CoralLight.setOnChange(com.solarbiscuit.atmosphera.lumis.color.ColoredLight::recolour);
        MinecraftForge.EVENT_BUS.addListener((net.minecraftforge.client.event.ClientPlayerNetworkEvent.LoggingOut e) ->
                com.solarbiscuit.atmosphera.lumis.coral.CoralLight.clientLeft());
        LightFeatures.register();
        com.solarbiscuit.atmosphera.lib.client.AtmosClient.onLeaveLevel(LightmapGrader::leaveLevel);
        SunShadows.register();
        com.solarbiscuit.atmosphera.lumis.shadow.OccupancyVolume.register();
        com.solarbiscuit.atmosphera.lumis.glow.OreGlow.register();
        com.solarbiscuit.atmosphera.lumis.sun.SunPass.register();
        LightShafts.register();
        com.solarbiscuit.atmosphera.lumis.color.ColoredLight.register();
        com.solarbiscuit.atmosphera.lumis.weather.WetSheen.register();
        com.solarbiscuit.atmosphera.lumis.post.LensEffects.register();
        // 0.10.9: /atmosphera reload shaders (and the reload key) rebuilds Lumis's post-pass programs too.
        com.solarbiscuit.atmosphera.lib.options.AtmosReload.register(MOD_ID, () -> {
            com.solarbiscuit.atmosphera.lumis.sun.SunPass.release();
            LightShafts.reloadShaders();
            com.solarbiscuit.atmosphera.lumis.post.LensEffects.reloadShaders();
            com.solarbiscuit.atmosphera.lumis.shadow.FarShadows.reloadShaders();
            com.solarbiscuit.atmosphera.lumis.shadow.HorizonMap.reloadShaders();
            // 0.14.0 (TA-16): the dimension light profiles are read again too.
            com.solarbiscuit.atmosphera.lumis.lightmap.DimensionProfiles.reload();
        });
        MinecraftForge.EVENT_BUS.addListener(EventPriority.LOW, Lumis::onRenderTick);
        MinecraftForge.EVENT_BUS.addListener((GameShuttingDownEvent e) -> stopping = true);
    }

    /**
     * 0.14.0 (R-3): Silent's Gems glowroses give 25% less light colour, as Botania's flowers. A file written before
     * (no {@code edge_fade} key) that still has the old default {@code emitter_scale} gets the new entry once; a changed
     * list is left alone.
     */
    private static void addGlowroseScale() {
        com.solarbiscuit.atmosphera.lib.options.ConfigMigration.Change change =
                com.solarbiscuit.atmosphera.lib.options.ConfigMigration.rewrite(MOD_ID + "-client.toml", "edge_fade",
                        "colored_light", java.util.regex.Pattern.compile("(?m)^(\\s*emitter_scale\\s*=\\s*)(\\[[^\\]\\r\\n]*\\])"),
                        value -> value.replace(" ", "").equals("[\"botania:*=0.75\"]")
                                ? "[\"botania:*=0.75\", \"silentgems:*_glowrose=0.75\"]" : null,
                        LOGGER, "light colour scale list");
        if (change != null) {
            LOGGER.info("[Lumis] Lumis 0.14.0 added Silent's Gems glowroses to colored_light.emitter_scale ({} -> {}).",
                    change.before(), change.after());
        }
    }

    /** Once per rendered frame, before the world is drawn: the sun model every later consumer reads. */
    private static void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START || stopping) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            com.solarbiscuit.atmosphera.lumis.color.ColoredLight.idle();
            return;
        }
        SunModel.update(mc.level, event.renderTickTime);
        LightmapGrader.checkDirty(mc);
        SunShadows.update(mc);
        com.solarbiscuit.atmosphera.lumis.shadow.OccupancyVolume.update(mc, SunShadows.ready());
        LightShafts.update(mc);
        com.solarbiscuit.atmosphera.lumis.color.ColoredLight.update(mc);
        com.solarbiscuit.atmosphera.lumis.weather.WetSheen.update(mc);
        com.solarbiscuit.atmosphera.lumis.post.LensEffects.update();
    }
}
