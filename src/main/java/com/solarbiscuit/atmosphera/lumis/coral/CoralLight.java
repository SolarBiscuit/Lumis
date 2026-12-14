package com.solarbiscuit.atmosphera.lumis.coral;

import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.mixin.BlockStateBaseAccessor;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.BaseCoralFanBlock;
import net.minecraft.world.level.block.BaseCoralWallFanBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CoralBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraftforge.common.ForgeConfigSpec;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.TagsUpdatedEvent;
import net.minecraftforge.event.TickEvent;
import net.minecraftforge.event.entity.player.PlayerEvent;
import net.minecraftforge.event.level.ChunkEvent;
import net.minecraftforge.event.server.ServerStoppedEvent;
import net.minecraftforge.eventbus.api.IEventBus;
import net.minecraftforge.fml.ModLoadingContext;
import net.minecraftforge.fml.config.ModConfig;
import net.minecraftforge.fml.event.config.ModConfigEvent;
import net.minecraftforge.fml.loading.FMLPaths;
import net.minecraftforge.network.NetworkDirection;
import net.minecraftforge.network.NetworkEvent;
import net.minecraftforge.network.NetworkRegistry;
import net.minecraftforge.network.PacketDistributor;
import net.minecraftforge.network.simple.SimpleChannel;
import net.minecraftforge.server.ServerLifecycleHooks;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

/**
 * 0.14.0 (R-1): coral plants and coral fans give real block light, so Lumis's light colour can colour it (it only
 * colours light the game emits). The cached light emission of their block states is raised once tags load
 * ({@link BlockStateBaseAccessor}): no cost on the light engine's path. Dead and bleached coral and coral blocks stay
 * dark.
 * <p>
 * Common code (no client classes, no AtmospheraLib: Lumis may run on a server without the library). The server decides
 * from its tags and {@code config/Atmosphera/lumis-common.toml}, and tells every client with Lumis through an optional
 * channel, so a client's own light engine always agrees with the server's light packets. A client never applies it on
 * a server without Lumis (no light flicker there), and drops it when it leaves. In singleplayer the client and the
 * integrated server share the block states.
 * <p>
 * Chunks saved before keep their stored light: when such a chunk loads, the server re-checks the light of its coral
 * (sections whose palette holds no coral are skipped).
 */
public final class CoralLight {
    /**
     * Live coral plants and fans that may not be in the vanilla tags (Hybrid Aquatic's deep corals and its fans).
     * Made on first use (not while the mod is constructed, before anything needs the registries).
     */
    private static TagKey<Block> glowingCorals;

    private static final String VERSION = "1";
    /** Made in {@link #init}; null in the offline shader dump (tools/common/voxy-glsl-check), which has no networking. */
    private static SimpleChannel channel;

    private static ForgeConfigSpec spec;
    private static ForgeConfigSpec.BooleanValue enabled;
    private static ForgeConfigSpec.IntValue plantLevel;
    private static ForgeConfigSpec.IntValue fanLevel;
    private static ForgeConfigSpec.ConfigValue<List<? extends String>> extraBlocks;

    /** The light level applied per block (empty = none), and each changed state's own level. Guarded by the class. */
    private static Map<Block, Integer> applied = Map.of();
    private static final Map<BlockState, Integer> ORIGINAL = new IdentityHashMap<>();
    /**
     * Every coral block the server's light checks look at (also while the light is off, so light saved by an earlier
     * run is cleared). Replaced whole; read by the chunk checks.
     */
    private static volatile Set<Block> targets = Set.of();
    /** Client side: called after the applied levels changed (the light colour restarts). Null on a dedicated server. */
    private static volatile Runnable onChange;

    private record Pending(ServerLevel level, long chunk, int tries) {
    }

    /** Chunk loads (any thread) waiting for their light check on the server thread. */
    private static final ConcurrentLinkedQueue<Pending> PENDING = new ConcurrentLinkedQueue<>();
    private static final int CHUNKS_PER_TICK = 16;
    /** Ticks a chunk may stay not yet fully loaded before its check is dropped. */
    private static final int MAX_TRIES = 200;
    private static int relitThisRun;

    private CoralLight() {
    }

    /** Both sides, from Lumis's constructor (before it stops on a dedicated server). */
    public static void init(IEventBus modBus) {
        if (Boolean.getBoolean("atmosphera.offlineDump")) {
            return;
        }
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        b.comment("Coral light (Lumis 0.14.0): live coral plants and coral fans give block light, so Lumis colours it.",
                "Decided by the server (or the singleplayer world) and sent to clients with Lumis. A client never applies it",
                "on a server without Lumis. It changes the light level, so mobs that need darkness spawn less near coral.").push("coral_light");
        enabled = b.comment("Live coral plants and fans give light. Off: coral is dark, as in vanilla (light saved",
                "while it was on is cleared as chunks load).").define("enabled", true);
        plantLevel = b.comment("Light level of coral plants (tube, brain, bubble, fire, horn and modded ones).")
                .defineInRange("plant_level", 6, 0, 15);
        fanLevel = b.comment("Light level of coral fans, on the floor and on walls.").defineInRange("fan_level", 4, 0, 15);
        extraBlocks = b.comment("More blocks that glow like coral: \"modid:block\" (plant level, or fan level when its id",
                        "has \"fan\") or \"modid:block=level\". The block tag lumis:glowing_corals works too.")
                .defineListAllowEmpty(List.of("extra_blocks"), List::of, o -> o instanceof String);
        b.pop();
        spec = b.build();
        try {
            Files.createDirectories(FMLPaths.CONFIGDIR.get().resolve("Atmosphera"));
        } catch (Exception e) {
            Lumis.LOGGER.warn("Could not create config/Atmosphera: {}", e.toString());
        }
        ModLoadingContext.get().registerConfig(ModConfig.Type.COMMON, spec, "Atmosphera/lumis-common.toml");
        modBus.addListener(CoralLight::onConfigReload);

        channel = NetworkRegistry.newSimpleChannel(new ResourceLocation(Lumis.MOD_ID, "coral"), () -> VERSION,
                NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION));
        channel.registerMessage(0, Levels.class, Levels::encode, Levels::decode, Levels::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onTags);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onLogin);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onChunkLoad);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onServerTick);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onServerStopped);
    }

    /** Client side, from Lumis's constructor: what to run after the applied levels changed. */
    public static void setOnChange(Runnable r) {
        onChange = r;
    }

    // ---- Server ----

    private static void onTags(TagsUpdatedEvent event) {
        if (event.getUpdateCause() != TagsUpdatedEvent.UpdateCause.SERVER_DATA_LOAD) {
            return;
        }
        applyServer();
    }

    private static void onConfigReload(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() != spec) {
            return;
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            server.execute(CoralLight::applyServer);
        }
    }

    /** Resolves the coral blocks from the server's tags and config, applies them, and tells the clients. */
    private static void applyServer() {
        Map<Block, Integer> levels = new LinkedHashMap<>();
        Set<Block> found = Collections.newSetFromMap(new IdentityHashMap<>());
        resolve(levels, found);
        targets = Set.copyOf(found);
        boolean changed = apply(levels);
        if (changed || !levels.isEmpty()) {
            Lumis.LOGGER.info("Coral light: {} coral blocks give light ({} coral blocks known).", levels.size(), found.size());
        }
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (changed && server != null) {
            Levels msg = Levels.of(snapshot());
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                send(player, msg);
            }
        }
    }

    private static void resolve(Map<Block, Integer> levels, Set<Block> found) {
        if (glowingCorals == null) {
            glowingCorals = TagKey.create(net.minecraft.core.registries.Registries.BLOCK,
                    new ResourceLocation(Lumis.MOD_ID, "glowing_corals"));
        }
        TagKey<Block> glowing = glowingCorals;
        boolean on = enabled.get();
        int plant = plantLevel.get();
        int fan = fanLevel.get();
        for (Block block : BuiltInRegistries.BLOCK) {
            BlockState state = block.defaultBlockState();
            boolean coral = state.is(BlockTags.CORALS) || state.is(BlockTags.WALL_CORALS)
                    || state.is(BlockTags.CORAL_PLANTS) || state.is(glowing);
            if (!coral || !living(block)) {
                continue;
            }
            found.add(block);
            if (on) {
                levels.put(block, isFan(block) ? fan : plant);
            }
        }
        for (String entry : extraBlocks.get()) {
            int eq = entry.indexOf('=');
            String id = (eq < 0 ? entry : entry.substring(0, eq)).trim();
            ResourceLocation key = ResourceLocation.tryParse(id);
            if (key == null || !BuiltInRegistries.BLOCK.containsKey(key)) {
                continue;
            }
            Block block = BuiltInRegistries.BLOCK.get(key);
            int level = isFan(block) ? fan : plant;
            if (eq >= 0) {
                try {
                    level = Math.max(0, Math.min(15, Integer.parseInt(entry.substring(eq + 1).trim())));
                } catch (NumberFormatException e) {
                    Lumis.LOGGER.warn("Coral light: not a number in extra_blocks entry \"{}\"", entry);
                }
            }
            found.add(block);
            if (on) {
                levels.put(block, level);
            }
        }
        levels.values().removeIf(v -> v <= 0);
    }

    /** Dead and bleached coral and coral blocks never glow, whatever a tag says. */
    private static boolean living(Block block) {
        String path = BuiltInRegistries.BLOCK.getKey(block).getPath();
        return !(block instanceof CoralBlock) && !path.contains("dead") && !path.contains("bleached")
                && !path.endsWith("_block");
    }

    private static boolean isFan(Block block) {
        return block instanceof BaseCoralFanBlock || block instanceof BaseCoralWallFanBlock
                || BuiltInRegistries.BLOCK.getKey(block).getPath().contains("fan");
    }

    private static void onLogin(PlayerEvent.PlayerLoggedInEvent event) {
        if (event.getEntity() instanceof ServerPlayer player) {
            send(player, Levels.of(snapshot()));
        }
    }

    private static void send(ServerPlayer player, Levels msg) {
        if (channel != null && player.connection != null && channel.isRemotePresent(player.connection.connection)) {
            channel.send(PacketDistributor.PLAYER.with(() -> player), msg);
        }
    }

    private static void onServerStopped(ServerStoppedEvent event) {
        PENDING.clear();
        targets = Set.of();
        apply(Map.of());
        relitThisRun = 0;
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && !event.isNewChunk() && !targets.isEmpty()) {
            PENDING.add(new Pending(level, event.getChunk().getPos().toLong(), 0));
        }
    }

    private static final List<Pending> RETRY = new ArrayList<>();

    /** Server thread: re-checks the light of coral in chunks loaded from disk (light saved by another setting). */
    private static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END || PENDING.isEmpty()) {
            return;
        }
        Set<Block> blocks = targets;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int relit = 0;
        for (int n = 0; n < CHUNKS_PER_TICK; n++) {
            Pending p = PENDING.poll();
            if (p == null) {
                break;
            }
            int cx = ChunkPos.getX(p.chunk());
            int cz = ChunkPos.getZ(p.chunk());
            LevelChunk chunk = p.level().getChunkSource().getChunkNow(cx, cz);
            if (chunk == null) {
                if (p.tries() < MAX_TRIES) {
                    RETRY.add(new Pending(p.level(), p.chunk(), p.tries() + 1));
                }
                continue;
            }
            relit += check(p.level(), chunk, blocks, pos);
        }
        PENDING.addAll(RETRY);
        RETRY.clear();
        if (relit > 0 && relitThisRun == 0) {
            Lumis.LOGGER.info("Coral light: updating the light of coral in chunks saved with another coral setting.");
        }
        relitThisRun += relit;
    }

    private static int check(ServerLevel level, LevelChunk chunk, Set<Block> blocks, BlockPos.MutableBlockPos pos) {
        LevelChunkSection[] sections = chunk.getSections();
        int relit = 0;
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            if (section == null || section.hasOnlyAir() || !section.maybeHas(s -> blocks.contains(s.getBlock()))) {
                continue;
            }
            int y0 = chunk.getSectionYFromSectionIndex(i) << 4;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        if (!blocks.contains(state.getBlock())) {
                            continue;
                        }
                        pos.set(x0 + x, y0 + y, z0 + z);
                        int emission = state.getLightEmission();
                        int stored = level.getBrightness(LightLayer.BLOCK, pos);
                        if (emission != 0 ? stored < emission : stored > 0) {
                            level.getChunkSource().getLightEngine().checkBlock(pos.immutable());
                            relit++;
                        }
                    }
                }
            }
        }
        return relit;
    }

    // ---- Both sides ----

    private static synchronized Map<Block, Integer> snapshot() {
        return applied;
    }

    /**
     * Sets the light emission of every state of the given blocks (never lower than its own), restoring the states of
     * blocks no longer listed. Returns true when anything changed.
     */
    private static synchronized boolean apply(Map<Block, Integer> levels) {
        if (levels.equals(applied)) {
            return false;
        }
        for (Map.Entry<BlockState, Integer> e : ORIGINAL.entrySet()) {
            ((BlockStateBaseAccessor) e.getKey()).lumis$setLightEmission(e.getValue());
        }
        ORIGINAL.clear();
        for (Map.Entry<Block, Integer> e : levels.entrySet()) {
            int level = e.getValue();
            for (BlockState state : e.getKey().getStateDefinition().getPossibleStates()) {
                int own = state.getLightEmission();
                if (own >= level) {
                    continue;
                }
                ORIGINAL.put(state, own);
                ((BlockStateBaseAccessor) state).lumis$setLightEmission(level);
            }
        }
        applied = Map.copyOf(levels);
        Runnable r = onChange;
        if (r != null) {
            r.run();
        }
        return true;
    }

    /** Client: the server's coral levels arrived (main thread). */
    private static void applyFromServer(Map<ResourceLocation, Integer> ids) {
        Map<Block, Integer> levels = new LinkedHashMap<>();
        for (Map.Entry<ResourceLocation, Integer> e : ids.entrySet()) {
            if (BuiltInRegistries.BLOCK.containsKey(e.getKey()) && e.getValue() > 0) {
                levels.put(BuiltInRegistries.BLOCK.get(e.getKey()), Math.min(15, e.getValue()));
            }
        }
        if (apply(levels)) {
            Lumis.LOGGER.info("Coral light: {} coral blocks give light on this server.", levels.size());
        }
    }

    /**
     * Client, when it leaves a server: coral goes dark again, so a server without Lumis never sees a lit coral. In
     * singleplayer the integrated server stops too and does the same.
     */
    public static void clientLeft() {
        apply(Map.of());
    }

    /** Server to client: the coral blocks and their light levels (empty = none). */
    private record Levels(Map<ResourceLocation, Integer> ids) {
        static Levels of(Map<Block, Integer> levels) {
            Map<ResourceLocation, Integer> ids = new LinkedHashMap<>();
            for (Map.Entry<Block, Integer> e : levels.entrySet()) {
                ids.put(BuiltInRegistries.BLOCK.getKey(e.getKey()), e.getValue());
            }
            return new Levels(ids);
        }

        void encode(FriendlyByteBuf buf) {
            buf.writeVarInt(ids.size());
            for (Map.Entry<ResourceLocation, Integer> e : ids.entrySet()) {
                buf.writeResourceLocation(e.getKey());
                buf.writeByte(e.getValue());
            }
        }

        static Levels decode(FriendlyByteBuf buf) {
            int n = Math.min(buf.readVarInt(), 4096);
            Map<ResourceLocation, Integer> ids = new LinkedHashMap<>();
            for (int i = 0; i < n; i++) {
                ids.put(buf.readResourceLocation(), (int) buf.readByte());
            }
            return new Levels(ids);
        }

        void handle(Supplier<NetworkEvent.Context> ctx) {
            Map<ResourceLocation, Integer> copy = ids;
            ctx.get().enqueueWork(() -> applyFromServer(copy));
            ctx.get().setPacketHandled(true);
        }
    }
}
