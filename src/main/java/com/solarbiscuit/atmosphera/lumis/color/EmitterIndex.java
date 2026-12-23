package com.solarbiscuit.atmosphera.lumis.color;

import com.solarbiscuit.atmosphera.lib.world.SectionReader;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;

import java.util.Arrays;
import java.util.function.IntConsumer;

/**
 * Light-emitting blocks of the loaded chunks, per chunk section: an immutable {@code int[]} per section with one entry
 * per emitter, {@code localIndex (12 bits) | level << 12 (4 bits) | chroma << 16 (16 bits, see EmitterColors)}.
 * Sections without emitters have no entry. Render thread only: chunk scans (within a time budget), block changes and
 * the colour volume's scheduling all run there, so a plain fastutil map serves (no {@code Long} boxing per access).
 * Arrays are never changed after they are stored.
 * <p>
 * 0.5.11: sections are read straight from their palette ({@link SectionReader}), each distinct block state classified
 * once per scan, instead of 4096 {@code getBlockState} calls; the first scans of a session are checked against the
 * {@code getBlockState} path. Block changes queue their section once and it is rescanned in the next drain, so a
 * {@code /fill} of thousands of lights rescans each section once, not once per light.
 */
final class EmitterIndex {
    private static final long SCAN_BUDGET_NS = 100_000L;
    private static final int[] NONE = new int[0];

    private static final Long2ObjectOpenHashMap<int[]> SECTIONS = new Long2ObjectOpenHashMap<>();
    /**
     * 0.14.0 (TA-12.1): chunks waiting for their scan, by key (the chunk is looked up when its turn comes, and an
     * unloaded chunk's key is removed), so the queue never holds an unloaded chunk.
     */
    private static final LongLinkedOpenHashSet QUEUE = new LongLinkedOpenHashSet(1024);
    /**
     * 0.14.0 (TA-15.1): block classes whose light depends on their position (Forge's level-aware
     * {@code getLightEmission(state, level, pos)}, as FramedBlocks' camouflaged blocks): their sections are scanned
     * block by block with the level-aware light.
     */
    private static final ClassValue<Boolean> POS_LIGHT = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("getLightEmission", BlockState.class, net.minecraft.world.level.BlockGetter.class,
                        BlockPos.class).getDeclaringClass() != net.minecraftforge.common.extensions.IForgeBlock.class;
            } catch (NoSuchMethodException | RuntimeException | LinkageError e) {
                return false;
            }
        }
    };
    /** 0.14.0 (TA-17g): render thread only. */
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();
    /** Emitters of the section being scanned (render thread), copied to an exact-size array when stored. */
    private static final int[] FOUND = new int[16 * 16 * 16];
    /** Sections whose emitters changed by a block change, rescanned once in the next drain. */
    private static final LongLinkedOpenHashSet RESCAN = new LongLinkedOpenHashSet(256);

    private static final SectionReader READER = new SectionReader();
    /** Palette id -> emitter word ({@code level << 12 | chroma << 16}, 0 = no light) for the scan stamped {@link #stamp}. */
    private static int[] idWord = new int[256];
    private static int[] idStamp = new int[256];
    /** 0.13.0: palette ids whose state has a block entity (a holder such as Amendments' wall lantern), this scan. */
    private static boolean[] idHolder = new boolean[256];
    /** FOUND entries of holder states in the section being scanned. */
    private static final int[] HOLDERS = new int[16 * 16 * 16];
    private static int holderCount;
    /** 0.13.0: sections to rescan once a placed holder's block entity data has arrived (key, due time in ns). */
    private static final it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap LATER = new it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap();
    private static int stamp;
    private static final Collect COLLECT = new Collect();
    /** Palette scans still compared with the getBlockState path this session. */
    private static int verifyLeft = 64;
    private static final int[] CHECK = new int[16 * 16 * 16];

    /** Called for every section whose emitters changed (the colour volume recomputes around it). */
    interface Listener {
        void emittersChanged(int sx, int sy, int sz);
    }

    private EmitterIndex() {
    }

    static void clear() {
        SECTIONS.clear();
        QUEUE.clear();
        RESCAN.clear();
        LATER.clear();
        // 0.14.0 (TA-12.2): a big world's tables shrink back when it is left.
        SECTIONS.trim();
        QUEUE.trim(1024);
        LATER.trim();
        // 0.18.0 (A-015): these grew to a big modpack's palette and stayed.
        RESCAN.trim(256);
        if (idStamp.length > 256) {
            idWord = new int[256];
            idStamp = new int[256];
            idHolder = new boolean[256];
            stamp = 0;
        }
        verifyLeft = 64;
    }

    /** 0.14.0 (TA-15.1): a state whose light may depend on where it is (it has a block entity and overrides it). */
    private static boolean posLight(BlockState state) {
        return state.hasBlockEntity() && POS_LIGHT.get(state.getBlock().getClass());
    }

    static int size() {
        return SECTIONS.size();
    }

    static int[] get(int sx, int sy, int sz) {
        int[] e = SECTIONS.get(SectionPos.asLong(sx, sy, sz));
        return e == null ? NONE : e;
    }

    static void onChunkLoad(LevelChunk chunk) {
        QUEUE.add(chunk.getPos().toLong());
    }

    static void onChunkUnload(LevelChunk chunk, Listener listener) {
        ChunkPos pos = chunk.getPos();
        QUEUE.remove(pos.toLong());
        int minSection = chunk.getMinSection();
        for (int i = 0; i < chunk.getSectionsCount(); i++) {
            if (SECTIONS.remove(SectionPos.asLong(pos.x, minSection + i, pos.z)) != null) {
                listener.emittersChanged(pos.x, minSection + i, pos.z);
            }
        }
    }

    /** Rescans sections changed by block changes, then scans queued chunks, within the time budget. Render thread. */
    static void drain(ClientLevel level, Listener listener) {
        long start = System.nanoTime();
        if (!LATER.isEmpty()) {
            // 0.13.8: the fast iterator reuses one entry (the entry-set iterator made one per element).
            var due = it.unimi.dsi.fastutil.longs.Long2LongMaps.fastIterator(LATER);
            while (due.hasNext()) {
                var e = due.next();
                if (start - e.getLongValue() >= 0L) {
                    RESCAN.add(e.getLongKey());
                    due.remove();
                }
            }
        }
        while (!RESCAN.isEmpty() && System.nanoTime() - start < SCAN_BUDGET_NS) {
            long key = RESCAN.removeFirstLong();
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, false);
            if (chunk == null) {
                continue;
            }
            int index = chunk.getSectionIndexFromSectionY(sy);
            if (index < 0 || index >= chunk.getSectionsCount()) {
                continue;
            }
            // 0.13.8: only when the list changed (a holder's late look, 0.13.0, mostly finds the same emitters);
            // the listener marks 27 sections of the colour volume for recomputing.
            int[] before = SECTIONS.get(key);
            scan(level, chunk.getSection(index), sx, sy, sz);
            if (!Arrays.equals(before, SECTIONS.get(key))) {
                listener.emittersChanged(sx, sy, sz);
            }
        }
        while (!QUEUE.isEmpty() && System.nanoTime() - start < SCAN_BUDGET_NS) {
            long chunkKey = QUEUE.removeFirstLong();
            LevelChunk chunk = level.getChunkSource().getChunk(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey), false);
            if (chunk == null) {
                continue;
            }
            ChunkPos pos = chunk.getPos();
            LevelChunkSection[] sections = chunk.getSections();
            int minSection = chunk.getMinSection();
            for (int i = 0; i < sections.length; i++) {
                if (scan(level, sections[i], pos.x, minSection + i, pos.z)) {
                    listener.emittersChanged(pos.x, minSection + i, pos.z);
                }
            }
        }
    }

    /**
     * A block changed: when an emitter came or went (or changed level or colour), its section is queued for a rescan
     * in the next drain (once, however many of its blocks change in between).
     */
    static void onBlockChanged(BlockPos pos, BlockState oldState, BlockState newState) {
        if (oldState.getLightEmission() == 0 && newState.getLightEmission() == 0 && !posLight(oldState)
                && !posLight(newState)) {
            return;
        }
        long key = SectionPos.asLong(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getY()), SectionPos.blockToSectionCoord(pos.getZ()));
        RESCAN.add(key);
        if (newState.hasBlockEntity()) {
            // 0.13.0: a holder's block entity data (what it holds) follows the block change; look again in 0.5 s.
            LATER.put(key, System.nanoTime() + 500_000_000L);
        }
    }

    /** Rebuilds one section's entry; true when it has emitters. */
    private static boolean scan(ClientLevel level, LevelChunkSection section, int sx, int sy, int sz) {
        long key = SectionPos.asLong(sx, sy, sz);
        if (section == null || section.hasOnlyAir()) {
            return SECTIONS.remove(key) != null;
        }
        boolean byPosition = section.maybeHas(EmitterIndex::posLight);
        if (!byPosition && !section.maybeHas(s -> s.getLightEmission() > 0)) {
            return SECTIONS.remove(key) != null;
        }
        int n;
        holderCount = 0;
        if (byPosition) {
            n = scanStates(level, section, sx, sy, sz, FOUND);
            holderCount = -1;
        } else if (READER.bind(section)) {
            n = scanPalette();
            if (verifyLeft > 0) {
                verifyLeft--;
                int m = scanStates(level, section, sx, sy, sz, CHECK);
                if (m != n || !Arrays.equals(FOUND, 0, n, CHECK, 0, m)) {
                    SectionReader.disable("emitter scan differed from getBlockState in section " + sx + " " + sy + " " + sz);
                    System.arraycopy(CHECK, 0, FOUND, 0, m);
                    n = m;
                    holderCount = -1;
                }
            }
        } else {
            n = scanStates(level, section, sx, sy, sz, FOUND);
            holderCount = -1;
        }
        if (n == 0) {
            return SECTIONS.remove(key) != null;
        }
        heldColours(level, section, sx, sy, sz, n);
        SECTIONS.put(key, Arrays.copyOf(FOUND, n));
        return true;
    }

    /** The bound section's emitters into {@link #FOUND} from its palette ids; returns the count. */
    private static int scanPalette() {
        int size = READER.paletteSize();
        if (size > idStamp.length) {
            int grown = Math.max(size, idStamp.length * 2);
            idStamp = new int[grown];
            idWord = new int[grown];
            idHolder = new boolean[grown];
            stamp = 0;
        }
        if (++stamp == Integer.MAX_VALUE) {
            Arrays.fill(idStamp, 0);
            stamp = 1;
        }
        COLLECT.index = 0;
        COLLECT.n = 0;
        READER.forEachId(COLLECT);
        return COLLECT.n;
    }

    private static int wordOf(int id) {
        if (id < idStamp.length && idStamp[id] == stamp) {
            return idWord[id];
        }
        BlockState state = READER.valueFor(id);
        int level = EmitterScale.level(state, state.getLightEmission());
        int word = level <= 0 ? 0 : Math.min(level, 15) << 12 | EmitterColors.of(state) << 16;
        if (id < idStamp.length) {
            idStamp[id] = stamp;
            idWord[id] = word;
            idHolder[id] = word != 0 && state.hasBlockEntity();
        }
        return word;
    }

    /** Storage-order consumer: palette id per block, index = {@code y << 8 | z << 4 | x}. */
    private static final class Collect implements IntConsumer {
        int index;
        int n;

        @Override
        public void accept(int id) {
            int word = wordOf(id);
            if (word != 0) {
                if (id < idHolder.length && idHolder[id] && idStamp[id] == stamp) {
                    HOLDERS[holderCount++] = n;
                }
                FOUND[n++] = index | word;
            }
            index++;
        }
    }

    /**
     * The 0.5.10 path (one getBlockState per block): fallback, self-check and (0.14.0, TA-15.1) sections with blocks
     * whose light depends on their position; returns the count.
     */
    private static int scanStates(ClientLevel world, LevelChunkSection section, int sx, int sy, int sz, int[] out) {
        int n = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState state = section.getBlockState(x, y, z);
                    int raw = world != null && posLight(state)
                            ? state.getLightEmission(world, POS.set(sx * 16 + x, sy * 16 + y, sz * 16 + z))
                            : state.getLightEmission();
                    int level = EmitterScale.level(state, raw);
                    if (level <= 0) {
                        continue;
                    }
                    out[n++] = (y << 8 | z << 4 | x) | Math.min(level, 15) << 12 | EmitterColors.of(state) << 16;
                }
            }
        }
        return n;
    }

    /**
     * 0.13.0: emitters that hold another block (Amendments' wall lantern holding an Additional Lanterns lantern, any
     * block entity with {@code getHeldBlock()}) take the held block's light colour instead of their own id's (every
     * wall lantern was the neutral flame colour). {@code holderCount} -1: the palette path did not run, so every
     * emitter with a block entity is checked.
     */
    private static void heldColours(ClientLevel level, LevelChunkSection section, int sx, int sy, int sz, int n) {
        if (level == null || holderCount == 0) {
            return;
        }
        BlockPos.MutableBlockPos pos = POS;
        int count = holderCount < 0 ? n : holderCount;
        for (int k = 0; k < count; k++) {
            int i = holderCount < 0 ? k : HOLDERS[k];
            int entry = FOUND[i];
            int local = entry & 0xFFF;
            int x = local & 15, y = local >> 8, z = (local >> 4) & 15;
            if (holderCount < 0 && !section.getBlockState(x, y, z).hasBlockEntity()) {
                continue;
            }
            pos.set(sx * 16 + x, sy * 16 + y, sz * 16 + z);
            BlockState held = HeldBlocks.held(level.getBlockEntity(pos));
            if (held != null && held.getLightEmission() > 0) {
                FOUND[i] = (entry & 0xFFFF) | EmitterColors.of(held) << 16;
            }
        }
    }
}
