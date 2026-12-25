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
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 0.14.0 (R-1): coral plants and coral fans give real block light, so Lumis's light color can color it (it only
 * colors light the game emits). The cached light emission of their block states is raised once tags load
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
    /** Client side: called after the applied levels changed (the light color restarts). Null on a dedicated server. */
    private static volatile Runnable onChange;

    /**
     * 0.17.2 (deep-dive B-001): one level's chunks waiting for their light check, each once, in arrival order, with the
     * number of ticks each has waited for its chunk to finish loading. Before, every load added an entry (a chunk loaded
     * twice was checked twice), nothing capped the queue, and a level's entries stayed after it unloaded.
     */
    private static final class Waiting {
        final it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet chunks = new it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet();
        final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap tries = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    }

    /** Chunk loads (any thread) waiting for their light check on the server thread, by level. Guarded by itself. */
    private static final java.util.Map<ServerLevel, Waiting> PENDING = new java.util.IdentityHashMap<>();
    /** At most this many chunks wait per level; past it a load is not checked (one warning per run). */
    private static final int MAX_WAITING = 65536;
    private static boolean warnedFull;
    private static final int CHUNKS_PER_TICK = 16;
    private static final ServerLevel[] BATCH_LEVEL = new ServerLevel[CHUNKS_PER_TICK];
    private static final long[] BATCH_CHUNK = new long[CHUNKS_PER_TICK];
    private static final int[] BATCH_TRIES = new int[CHUNKS_PER_TICK];
    /** Ticks a chunk may stay not yet fully loaded before its check is dropped. */
    private static final int MAX_TRIES = 200;
    private static int relitThisRun;

    private CoralLight() {
    }

    /** Both sides, from Lumis's constructor (before it stops on a dedicated server). */
    public static void init(IEventBus modBus) {
        ForgeConfigSpec.Builder b = new ForgeConfigSpec.Builder();
        // 0.20.2: the parts and the order of AtmospheraLib's TomlComments, by hand: a dedicated server may run Lumis without the
        // library. The library's TomlCommentsTest checks them.
        String applies = " Applies when the world or the server starts, or when the game notices the saved file.";
        b.comment(" Coral light: live coral plants and coral fans give block light, so Lumis colors it. Decided by the",
                " server (or the singleplayer world) and sent to clients with Lumis. A client never applies it on a",
                " server without Lumis. It changes the light level, so mobs that need darkness spawn less near coral.")
                .push("coral_light");
        enabled = b.comment(" Coral light (only in this file)",
                " Live coral plants and fans give light. Off: coral is dark, as in vanilla (light saved while it was on",
                " is cleared as chunks load).", " Default: true.", applies).define("enabled", true);
        plantLevel = b.comment(" Coral plant light (only in this file)",
                " Light level of coral plants (tube, brain, bubble, fire, horn and modded ones). A torch has 14.",
                " Default: 6.", applies).defineInRange("plant_level", 6, 0, 15);
        fanLevel = b.comment(" Coral fan light (only in this file)", " Light level of coral fans, on the floor and on walls.",
                " Default: 4.", applies).defineInRange("fan_level", 4, 0, 15);
        extraBlocks = b.comment(" More glowing blocks (only in this file)",
                        " Blocks that glow like coral: \"modid:block\" (plant level, or fan level when its id has \"fan\") or",
                        " \"modid:block=level\". The block tag lumis:glowing_corals works too.",
                        " A list: [\"first\", \"second\"]. Default: [] (empty).", applies)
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
        if (Boolean.getBoolean("atmosphera.offlineDump")) {
            return; // no networking offline; the config above is registered, so that the tests see it (0.20.2)
        }

        channel = NetworkRegistry.newSimpleChannel(new ResourceLocation(Lumis.MOD_ID, "coral"), () -> VERSION,
                NetworkRegistry.acceptMissingOr(VERSION), NetworkRegistry.acceptMissingOr(VERSION));
        channel.registerMessage(0, Levels.class, Levels::encode, Levels::decode, Levels::handle,
                Optional.of(NetworkDirection.PLAY_TO_CLIENT));
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onTags);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onLogin);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onChunkLoad);
        MinecraftForge.EVENT_BUS.addListener(CoralLight::onLevelUnload);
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
                    // 0.18.0 (B-009): the entry is left out (the block glowed at the plant level instead).
                    Lumis.LOGGER.warn("Coral light: not a number in extra_blocks entry \"{}\"; it is ignored", entry);
                    continue;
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
        synchronized (PENDING) {
            PENDING.clear();
            warnedFull = false;
        }
        targets = Set.of();
        apply(Map.of());
        relitThisRun = 0;
    }

    private static void onChunkLoad(ChunkEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level && !event.isNewChunk() && !targets.isEmpty()) {
            long chunk = event.getChunk().getPos().toLong();
            synchronized (PENDING) {
                Waiting waiting = PENDING.computeIfAbsent(level, l -> new Waiting());
                if (waiting.chunks.size() < MAX_WAITING) {
                    waiting.chunks.add(chunk);
                } else if (!warnedFull) {
                    warnedFull = true;
                    Lumis.LOGGER.warn("Coral light: more than {} chunks of {} wait for their light check; later ones are "
                            + "not checked.", MAX_WAITING, level.dimension().location());
                }
            }
        }
    }

    /** 0.17.2 (B-001): an unloaded level's waiting chunks go with it (they held the ServerLevel). */
    private static void onLevelUnload(net.minecraftforge.event.level.LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            synchronized (PENDING) {
                PENDING.remove(level);
            }
        }
    }

    /** Server thread: re-checks the light of coral in chunks loaded from disk (light saved by another setting). */
    private static void onServerTick(TickEvent.ServerTickEvent event) {
        if (event.phase != TickEvent.Phase.END) {
            return;
        }
        // Up to 16 chunks are taken out under the lock and checked outside it (chunk loads add from other threads).
        int taken = 0;
        synchronized (PENDING) {
            if (PENDING.isEmpty()) {
                return;
            }
            var levels = PENDING.entrySet().iterator();
            while (levels.hasNext() && taken < CHUNKS_PER_TICK) {
                var entry = levels.next();
                Waiting waiting = entry.getValue();
                while (!waiting.chunks.isEmpty() && taken < CHUNKS_PER_TICK) {
                    long chunk = waiting.chunks.removeFirstLong();
                    BATCH_LEVEL[taken] = entry.getKey();
                    BATCH_CHUNK[taken] = chunk;
                    BATCH_TRIES[taken] = waiting.tries.remove(chunk);
                    taken++;
                }
                if (waiting.chunks.isEmpty()) {
                    levels.remove();
                }
            }
        }
        Set<Block> blocks = targets;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int relit = 0;
        for (int n = 0; n < taken; n++) {
            ServerLevel level = BATCH_LEVEL[n];
            BATCH_LEVEL[n] = null;
            long packed = BATCH_CHUNK[n];
            LevelChunk chunk = level.getChunkSource().getChunkNow(ChunkPos.getX(packed), ChunkPos.getZ(packed));
            if (chunk == null) {
                int tries = BATCH_TRIES[n] + 1;
                if (tries <= MAX_TRIES) {
                    synchronized (PENDING) {
                        Waiting waiting = PENDING.computeIfAbsent(level, l -> new Waiting());
                        if (waiting.chunks.add(packed)) {
                            waiting.tries.put(packed, tries);
                        }
                    }
                }
                continue;
            }
            relit += check(level, chunk, blocks, pos);
        }
        if (relit > 0 && relitThisRun == 0) {
            Lumis.LOGGER.info("Coral light: updating the light of coral in chunks saved with another coral setting.");
        }
        relitThisRun += relit;
    }

    private static int check(ServerLevel level, LevelChunk chunk, Set<Block> blocks, BlockPos.MutableBlockPos pos) {
        LevelChunkSection[] sections = chunk.getSections();
        int relit = 0;
        java.util.function.Predicate<BlockState> listed = s -> blocks.contains(s.getBlock()); // one per chunk (0.18.0)
        int x0 = chunk.getPos().getMinBlockX();
        int z0 = chunk.getPos().getMinBlockZ();
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection section = sections[i];
            if (section == null || section.hasOnlyAir() || !section.maybeHas(listed)) {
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
                        int emission = state.getLightEmission(level, pos);
                        int stored = level.getBrightness(LightLayer.BLOCK, pos);
                        if (stored < emission || stored > emission && unexplained(level, pos, stored)) {
                            level.getChunkSource().getLightEngine().checkBlock(pos.immutable());
                            relit++;
                        }
                    }
                }
            }
        }
        return relit;
    }

    /**
     * 0.18.0 (B-008): light above the block's own that no neighbor passes on: left from a brighter setting. Before, dark
     * coral lit by a torch was checked again at every load, and coral saved at a higher level was never lowered.
     */
    private static boolean unexplained(ServerLevel level, BlockPos.MutableBlockPos pos, int stored) {
        int x = pos.getX(), y = pos.getY(), z = pos.getZ();
        int brightest = 0;
        for (net.minecraft.core.Direction d : DIRECTIONS) {
            pos.set(x + d.getStepX(), y + d.getStepY(), z + d.getStepZ());
            brightest = Math.max(brightest, level.getBrightness(LightLayer.BLOCK, pos));
        }
        pos.set(x, y, z);
        return stored > brightest - 1;
    }

    private static final net.minecraft.core.Direction[] DIRECTIONS = net.minecraft.core.Direction.values();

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
        // 0.18.0 (B-002): each state goes straight to its new level. All were set back first, so a light worker reading
        // in between (chunks being lit during a reload) saw coral that stays lit as dark.
        Map<BlockState, Integer> before = new IdentityHashMap<>(ORIGINAL);
        ORIGINAL.clear();
        for (Map.Entry<Block, Integer> e : levels.entrySet()) {
            int level = e.getValue();
            for (BlockState state : e.getKey().getStateDefinition().getPossibleStates()) {
                Integer was = before.get(state);
                int own = was != null ? was : state.getLightEmission();
                if (own >= level) {
                    continue;
                }
                before.remove(state);
                ORIGINAL.put(state, own);
                if (state.getLightEmission() != level) {
                    ((BlockStateBaseAccessor) state).lumis$setLightEmission(level);
                }
            }
        }
        for (Map.Entry<BlockState, Integer> e : before.entrySet()) {
            ((BlockStateBaseAccessor) e.getKey()).lumis$setLightEmission(e.getValue());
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
        private static final int MAX_IDS = 4096;

        static Levels of(Map<Block, Integer> levels) {
            Map<ResourceLocation, Integer> ids = new LinkedHashMap<>();
            for (Map.Entry<Block, Integer> e : levels.entrySet()) {
                ids.put(BuiltInRegistries.BLOCK.getKey(e.getKey()), e.getValue());
            }
            return new Levels(ids);
        }

        void encode(FriendlyByteBuf buf) {
            // 0.18.0 (B-009): no more than decode takes.
            int left = Math.min(ids.size(), MAX_IDS);
            buf.writeVarInt(left);
            for (Map.Entry<ResourceLocation, Integer> e : ids.entrySet()) {
                if (left-- <= 0) {
                    break;
                }
                buf.writeResourceLocation(e.getKey());
                buf.writeByte(e.getValue());
            }
        }

        static Levels decode(FriendlyByteBuf buf) {
            int n = buf.readVarInt();
            if (n < 0 || n > MAX_IDS) {
                throw new io.netty.handler.codec.DecoderException("Coral light: " + n + " blocks");
            }
            Map<ResourceLocation, Integer> ids = new LinkedHashMap<>();
            for (int i = 0; i < n; i++) {
                ids.put(buf.readResourceLocation(), (int) buf.readByte());
            }
            return new Levels(ids);
        }

        void handle(Supplier<NetworkEvent.Context> ctx) {
            Map<ResourceLocation, Integer> copy = ids;
            // 0.18.2: only while still connected; levels decoded just before a logout lit the corals of the next world
            com.solarbiscuit.atmosphera.lib.net.AtmosNet.onMainThread(ctx, () -> applyFromServer(copy));
        }
    }
}
