package com.solarbiscuit.atmosphera.lumis.shadow;

import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.NativeMemory;
import com.solarbiscuit.atmosphera.lib.gpu.TerrainSamplers;
import com.solarbiscuit.atmosphera.lib.shader.ShaderHook;
import com.solarbiscuit.atmosphera.lib.shader.ShaderSnippets;
import com.solarbiscuit.atmosphera.lib.world.SectionReader;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import com.solarbiscuit.atmosphera.lumis.LumisConfig;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.ChunkEvent;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.function.IntConsumer;

/**
 * 0.12.0: the near-field occupancy volume ({@code lumis:sun_occupancy}, option "Sun through windows"). One bit per
 * block for the 128 x 64 x 128 blocks round the camera (8 x 4 x 8 chunk sections), 1 where a block stops sunlight
 * (anything that does not let skylight through, leaves included; glass, air and water do not count), in an R32UI 3D
 * texture of 32 x 32 x 32 words: each word is a brick of 4 x 2 x 4 blocks, so one section is exactly 4 x 8 x 4 words
 * (512 bytes) and one upload. Addressed toroidally by world block coordinates (as the light colour volume), so moving
 * one section only rescans the new slab.
 * <p>
 * The terrain shading and the light-shaft march walk it a short way towards the sun (Amanatides-Woo, up to 32
 * blocks), where the 2.5D horizon map can only say "something above this column": sunlight through a window, a hole
 * in a roof, under a balcony. It only ever brightens what the horizon map shaded (see {@link ShadowGlsl#OCC}). A
 * section not scanned yet reads as solid, which is the horizon map's own answer. Render thread.
 * <p>
 * 0.15.0 "Glass" ({@code lumis:sun_glass}, option "Stained glass colors sunlight", 0% = off by default; a strength since 0.15.10): the texture is
 * RG32UI, R the solid bits and G the stained glass, so the walk learns both from one fetch. A second 128 x 64 x 128
 * RGBA8 texture, made when the first stained glass is seen, holds each pane's transmittance; only the cells with a
 * glass bit are ever read, so only sections holding glass upload to it. The box round all the window's glass goes to
 * the shaders, so a sunlit point walks only when its sun ray can reach it.
 */
public final class OccupancyVolume {
    public static AtmosFeature feature;
    public static AtmosFeature glassFeature;
    private static TerrainSamplers.Sampler sampler;
    private static TerrainSamplers.Sampler tintSampler;
    /** Whether the running volume records stained glass (its texture is then RG32UI). */
    private static boolean glass;
    private static int tintTexture;
    /** Upload buffer of one section's tints (16 x 16 x 16 RGBA8). */
    private static ByteBuffer tintUpload;
    /** Block classes: open, solid; {@code GLASS | rgb} is stained glass with that transmittance. */
    private static final int OPEN = 1, SOLID = 2, GLASS = 0x1000000;
    private static final int[] GLASS_WORDS = new int[4 * 8 * 4];
    /** The box round the scanned section's stained glass (4 bits each: x0, y0, z0, x1, y1, z1), -1 without any. */
    private static int scanBox = -1;
    /** Per slot, its {@link #scanBox}. */
    private static final int[] SLOT_BOX = new int[8 * 4 * 8];
    private static boolean boxDirty;
    /** The box round all the window's glass in world blocks (upper bounds exclusive); all 0 without any. */
    private static final int[] BOX_MIN = new int[3], BOX_MAX = new int[3];

    private static final int SX = 8, SY = 4, SZ = 8;
    private static final int SLOTS = SX * SY * SZ;
    private static final int WORDS_PER_SECTION = 4 * 8 * 4;
    private static final long SCAN_BUDGET_NS = 100_000L;
    private static final int UPLOADS_PER_FRAME = 32;
    /** Reach of the walk towards the sun: terrain and shafts (blocks). */
    // 0.13.1: 16 / 12 blocks (were 32 / 16): indoors the walks cost 0.06-0.10 ms of terrain at 1440p; 16 blocks still
    // take a ray out through a window, past which the height map answers.
    private static final float TERRAIN_REACH = 16f, SHAFT_REACH = 12f;

    private static int texture;
    private static boolean running;
    private static ClientLevel runningLevel; // changes of other levels are left out in the mixins (0.18.0, B-012)
    /** Section key held by each slot (Long.MIN_VALUE: none). */
    private static final long[] SLOT_KEY = new long[SLOTS];
    /** Window origin (sections) and the camera section it was set for. */
    private static int wx0, wy0, wz0;
    private static long windowFor = Long.MIN_VALUE;
    private static final LongLinkedOpenHashSet QUEUE = new LongLinkedOpenHashSet(512);
    private static ByteBuffer upload;
    /** 0.13.8: one int view of {@link #upload} (a new view was made per upload). */
    private static java.nio.IntBuffer uploadInts;
    private static final int[] WORDS = new int[WORDS_PER_SECTION];
    private static final SectionReader READER = new SectionReader();
    private static int[] idClass = new int[256];
    private static int[] idStamp = new int[256];
    private static int stamp;
    private static final Collect COLLECT = new Collect();
    private static int scanned;
    private static boolean logged;

    private OccupancyVolume() {
    }

    public static void register() {
        feature = AtmosFeature.builder(Lumis.MOD_ID, "sun_occupancy")
                .uses(AtmosFeature.Uses.TERRAIN_SHADER)
                .switchedBy(LumisConfig.nearOccupancy)
                .enabledWhen(() -> LumisConfig.shadows.enabled().get() && LumisConfig.sunShading.enabled().get()
                        && LumisConfig.nearOccupancy.enabled().get())
                .requiresGl(4, 6)
                .register();
        sampler = TerrainSamplers.request(feature, "lumis_OccTex", GL12C.GL_TEXTURE_3D, TerrainSamplers.Stage.FRAGMENT, 20,
                () -> texture);
        // Order 4: before the sun-shadow contract (5), which tests LUMIS_OCC in atmos_sunVisibility.
        ShaderSnippets.register(feature, ShaderHook.FRAG_DECL, ShaderSnippets.PASS_ALL, 4,
                "#define LUMIS_OCC\nuniform usampler3D lumis_OccTex;\n" + ShadowGlsl.OCC);
        registerGlass();
        FrameUniforms.vec4("lumis_OccCam", "xyz: camera position minus its block, w: 1 while the occupancy volume is on", out -> {
            Vec3 c = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            out[0] = (float) (c.x - Math.floor(c.x));
            out[1] = (float) (c.y - Math.floor(c.y));
            out[2] = (float) (c.z - Math.floor(c.z));
            out[3] = running && texture != 0 ? (LumisConfig.occupancyDebug.get() ? 2f : 1f) : 0f;
        });
        FrameUniforms.vec4("lumis_OccMin", "xyz: the window's lowest block minus the camera's block, w: terrain reach", out -> {
            Vec3 c = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            out[0] = wx0 * 16 - Mth.floor(c.x);
            out[1] = wy0 * 16 - Mth.floor(c.y);
            out[2] = wz0 * 16 - Mth.floor(c.z);
            out[3] = TERRAIN_REACH;
        });
        FrameUniforms.vec4("lumis_OccMod", "xyz: the camera's block modulo the window (128, 64, 128), w: shaft reach", out -> {
            Vec3 c = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
            out[0] = Mth.floor(c.x) & 127;
            out[1] = Mth.floor(c.y) & 63;
            out[2] = Mth.floor(c.z) & 127;
            out[3] = SHAFT_REACH;
        });
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        Arrays.fill(SLOT_BOX, -1);
        MinecraftForge.EVENT_BUS.addListener((ChunkEvent.Load e) -> {
            if (running && e.getLevel() == runningLevel && e.getChunk() instanceof LevelChunk chunk) {
                queueChunk(chunk.getPos().x, chunk.getPos().z);
            }
        });
    }

    /** 0.15.10: the share of the pane's colour at 100% on the slider (the 0.15.0 spike gave all of it: too strong). */
    private static final float GLASS_SCALE = 0.5f;

    private static void registerGlass() {
        glassFeature = AtmosFeature.builder(Lumis.MOD_ID, "sun_glass")
                .uses(AtmosFeature.Uses.TERRAIN_SHADER)
                // 0.15.10: switched by the strength slider (0 = off) instead of a switch of its own; no overlap switch.
                .enabledWhen(() -> LumisConfig.shadows.enabled().get() && LumisConfig.sunShading.enabled().get()
                        && LumisConfig.nearOccupancy.enabled().get() && LumisConfig.glassTint.get() > 0.0)
                .respectOverlapWhen(() -> true)
                .requiresGl(4, 6)
                .register();
        tintSampler = TerrainSamplers.request(glassFeature, "lumis_OccTint", GL12C.GL_TEXTURE_3D,
                TerrainSamplers.Stage.FRAGMENT, 19, () -> tintTexture);
        // Order 3: the macro before the walk (4) and the sun shading (20), in both stages.
        ShaderSnippets.register(glassFeature, ShaderHook.VERT_DECL, ShaderSnippets.PASS_ALL, 3,
                "#define LUMIS_GLASS\n");
        ShaderSnippets.register(glassFeature, ShaderHook.FRAG_DECL, ShaderSnippets.PASS_ALL, 3,
                "#define LUMIS_GLASS\nuniform sampler3D lumis_OccTint;\n"
                        + "vec3 lumis_sunGlass = vec3(1.0); // the last atmos_sunVisibility's glass\n");
        FrameUniforms.vec4("lumis_GlassMin",
                "xyz: the lowest stained-glass block of the window minus the camera's block, w: 1 when there is any",
                out -> {
                    glassBound(out, BOX_MIN);
                    out[3] = running && glass && BOX_MAX[0] > BOX_MIN[0] ? 1f : 0f;
                });
        FrameUniforms.vec4("lumis_GlassMax", "xyz: one past the highest stained-glass block, as lumis_GlassMin, w: tint strength 0..0.5", out -> {
            glassBound(out, BOX_MAX);
            out[3] = GLASS_SCALE * LumisConfig.glassTint.get().floatValue();
        });
    }

    private static void glassBound(float[] out, int[] bound) {
        Vec3 c = Minecraft.getInstance().gameRenderer.getMainCamera().getPosition();
        out[0] = bound[0] - Mth.floor(c.x);
        out[1] = bound[1] - Mth.floor(c.y);
        out[2] = bound[2] - Mth.floor(c.z);
    }

    /** Whether shaders that walk the volume read stained glass too. */
    public static boolean glassActive() {
        return glassFeature != null && glassFeature.isActive() && tintSampler.unit() >= 0;
    }

    /** The tint texture (0 while off or no stained glass seen), for the light-shaft march. */
    public static int tintTexture() {
        return running ? tintTexture : 0;
    }

    /** The texture (0 while off), for the light-shaft march. */
    public static int texture() {
        return running ? texture : 0;
    }

    /** Once per frame, after the sun shadows' update. */
    public static void update(Minecraft mc, boolean shadowsRunning) {
        ClientLevel level = mc.level;
        boolean want = shadowsRunning && level != null && feature.isActive() && sampler.unit() >= 0;
        if (!want || level != runningLevel || running && glass != glassActive()) {
            if (running) {
                release();
            }
            if (!want) {
                return;
            }
        }
        // 0.13.8: nothing queued and the window where it was: no upload this frame, so no unpack state either (it
        // cost a glGet and seven glPixelStorei every frame).
        if (running && QUEUE.isEmpty() && cameraSection(mc) == windowFor) {
            return;
        }
        // Tight unpacking for every upload below: vanilla leaves a row length set after its own uploads, and with it
        // the driver read far past the 512-byte section buffer (an access violation in the AMD driver).
        com.solarbiscuit.atmosphera.lib.gpu.Uploads.begin(4);
        try {
            if (!running) {
                create();
                runningLevel = level;
                running = true;
            }
            track(mc, level);
        } finally {
            com.solarbiscuit.atmosphera.lib.gpu.Uploads.end();
        }
    }

    private static void track(Minecraft mc, ClientLevel level) {
        long here = cameraSection(mc);
        if (here != windowFor) {
            windowFor = here;
            moveWindow(SectionPos.x(here) - SX / 2, SectionPos.y(here) - 1, SectionPos.z(here) - SZ / 2);
        }
        drain(level);
        if (boxDirty) {
            unionBoxes();
        }
    }

    /** The box round every slot's glass, in world blocks. */
    private static void unionBoxes() {
        boxDirty = false;
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
        int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        for (int slot = 0; slot < SLOTS; slot++) {
            int box = SLOT_BOX[slot];
            if (box == -1) {
                continue;
            }
            long key = SLOT_KEY[slot];
            int ox = SectionPos.x(key) << 4, oy = SectionPos.y(key) << 4, oz = SectionPos.z(key) << 4;
            x0 = Math.min(x0, ox + (box & 15));
            y0 = Math.min(y0, oy + (box >> 4 & 15));
            z0 = Math.min(z0, oz + (box >> 8 & 15));
            x1 = Math.max(x1, ox + (box >> 12 & 15) + 1);
            y1 = Math.max(y1, oy + (box >> 16 & 15) + 1);
            z1 = Math.max(z1, oz + (box >> 20 & 15) + 1);
        }
        boolean any = x1 != Integer.MIN_VALUE;
        BOX_MIN[0] = any ? x0 : 0;
        BOX_MIN[1] = any ? y0 : 0;
        BOX_MIN[2] = any ? z0 : 0;
        BOX_MAX[0] = any ? x1 : 0;
        BOX_MAX[1] = any ? y1 : 0;
        BOX_MAX[2] = any ? z1 : 0;
    }

    private static long cameraSection(Minecraft mc) {
        BlockPos pos = mc.gameRenderer.getMainCamera().getBlockPosition();
        return SectionPos.asLong(SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getY()),
                SectionPos.blockToSectionCoord(pos.getZ()));
    }

    /**
     * A block changed (render thread): its section is rescanned when the change opens or closes it to sunlight, or
     * changes its stained glass.
     */
    public static void onBlockChanged(BlockPos pos, BlockState oldState, BlockState newState) {
        if (!running || classOf(oldState) == classOf(newState)) {
            return;
        }
        long key = SectionPos.asLong(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getY()), SectionPos.blockToSectionCoord(pos.getZ()));
        if (SLOT_KEY[slotOf(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key))] == key) {
            QUEUE.add(key);
        }
    }

    /** 0.14.0 (TA-15.2): per block-state id, its class, 0 = not asked yet. Render thread; reset per level. */
    private static int[] classCache = new int[0];

    /** OPEN, SOLID, or GLASS | transmittance (the last only while the volume records glass). */
    private static int classOf(BlockState state) {
        int id = net.minecraft.world.level.block.Block.getId(state);
        int[] cache = classCache;
        if (id >= 0 && id < cache.length && cache[id] != 0) {
            return cache[id];
        }
        boolean solid;
        try {
            solid = !state.isAir() && !(state.getBlock() instanceof LiquidBlock)
                    && !state.propagatesSkylightDown(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        } catch (RuntimeException e) {
            // A modded block that needs a real level to answer: solid, as an unscanned section.
            solid = true;
        }
        int result = solid ? SOLID : glass && !state.isAir() ? glassClass(state) : OPEN;
        if (id >= 0) {
            if (id >= cache.length) {
                cache = Arrays.copyOf(cache,
                        Math.max(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.size(), id + 1));
                classCache = cache;
            }
            cache[id] = result;
        }
        return result;
    }

    /**
     * An open block that colours a beacon beam (stained glass and panes, modded ones too; Forge's
     * {@code getBeaconColorMultiplier}) is stained glass; its transmittance is the dye colour, partly brightened (a red
     * pane passes red well, black glass little of anything).
     */
    private static int glassClass(BlockState state) {
        float[] c;
        try {
            c = state.getBeaconColorMultiplier(runningLevel, BlockPos.ZERO, BlockPos.ZERO);
        } catch (RuntimeException e) {
            return OPEN;
        }
        if (c == null || c.length < 3) {
            return OPEN;
        }
        float scale = 0.5f + 0.5f * Math.max(c[0], Math.max(c[1], c[2]));
        int rgb = 0;
        for (int i = 0; i < 3; i++) {
            float t = 1f + (Mth.clamp(c[i] / scale, 0f, 1f) - 1f) * 0.85f;
            rgb |= Math.round(t * 255f) << (i * 8);
        }
        return GLASS | rgb;
    }

    private static int slotOf(int sx, int sy, int sz) {
        return (sx & (SX - 1)) + SX * ((sy & (SY - 1)) + SY * (sz & (SZ - 1)));
    }

    private static void moveWindow(int x0, int y0, int z0) {
        wx0 = x0;
        wy0 = y0;
        wz0 = z0;
        // 0.14.0 (TA-8.2): a window that changes whole (the first frame, a teleport) is reset to solid with one clear
        // (or not at all right after create(), which fills it so) instead of 256 section uploads.
        int changed = 0;
        for (int z = z0; z < z0 + SZ; z++) {
            for (int y = y0; y < y0 + SY; y++) {
                for (int x = x0; x < x0 + SX; x++) {
                    if (SLOT_KEY[slotOf(x, y, z)] != SectionPos.asLong(x, y, z)) {
                        changed++;
                    }
                }
            }
        }
        boolean whole = changed == SLOTS;
        if (whole && !freshlyCreated) {
            clearUnknown();
        }
        freshlyCreated = false;
        // Unknown until scanned: solid without glass, the horizon map's own answer (one buffer for every slot).
        if (!whole && changed > 0) {
            Arrays.fill(WORDS, -1);
            Arrays.fill(GLASS_WORDS, 0);
            packWords();
        }
        for (int z = z0; z < z0 + SZ; z++) {
            for (int y = y0; y < y0 + SY; y++) {
                for (int x = x0; x < x0 + SX; x++) {
                    long key = SectionPos.asLong(x, y, z);
                    int slot = slotOf(x, y, z);
                    if (SLOT_KEY[slot] != key) {
                        SLOT_KEY[slot] = key;
                        if (SLOT_BOX[slot] != -1) {
                            SLOT_BOX[slot] = -1;
                            boxDirty = true;
                        }
                        if (!whole) {
                            uploadWords(x, y, z);
                        }
                        QUEUE.add(key);
                    }
                }
            }
        }
    }

    private static void queueChunk(int chunkX, int chunkZ) {
        if (chunkX < wx0 || chunkX >= wx0 + SX || chunkZ < wz0 || chunkZ >= wz0 + SZ) {
            return;
        }
        for (int y = wy0; y < wy0 + SY; y++) {
            QUEUE.add(SectionPos.asLong(chunkX, y, chunkZ));
        }
    }

    private static void drain(ClientLevel level) {
        long start = System.nanoTime();
        int uploads = 0;
        while (!QUEUE.isEmpty() && uploads < UPLOADS_PER_FRAME && System.nanoTime() - start < SCAN_BUDGET_NS) {
            long key = QUEUE.removeFirstLong();
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            if (SLOT_KEY[slotOf(sx, sy, sz)] != key) {
                continue;
            }
            LevelChunk chunk = level.getChunkSource().getChunk(sx, sz, false);
            if (chunk == null) {
                // Not loaded: stays solid until its chunk arrives (queueChunk).
                continue;
            }
            int index = chunk.getSectionIndexFromSectionY(sy);
            LevelChunkSection section = index >= 0 && index < chunk.getSectionsCount() ? chunk.getSection(index) : null;
            scan(section);
            uploadSection(sx, sy, sz);
            int slot = slotOf(sx, sy, sz);
            if (SLOT_BOX[slot] != scanBox) {
                SLOT_BOX[slot] = scanBox;
                boxDirty = true;
            }
            uploads++;
            scanned++;
        }
        if (!logged && scanned >= SLOTS) {
            logged = true;
            Lumis.LOGGER.info("[Lumis] Sun occupancy volume filled ({} sections, {} KB{})", scanned, glass ? 256 : 128,
                    glass ? ", stained glass on" : "");
        }
    }

    /** One section's words into {@link #WORDS}. */
    private static void scan(LevelChunkSection section) {
        Arrays.fill(WORDS, 0);
        Arrays.fill(GLASS_WORDS, 0);
        scanBox = -1;
        if (section == null || section.hasOnlyAir()) {
            return;
        }
        if (READER.bind(section)) {
            int size = READER.paletteSize();
            if (size > idStamp.length) {
                int grown = Math.max(size, idStamp.length * 2);
                idStamp = new int[grown];
                idClass = new int[grown];
                stamp = 0;
            }
            if (++stamp == Integer.MAX_VALUE) {
                Arrays.fill(idStamp, 0);
                stamp = 1;
            }
            // 0.13.8: a small palette is classified first. With no solid entry the section is all open, with only
            // solid entries all solid (every block's id is in the palette), and neither needs the 4096-id walk.
            if (size <= 256) {
                int solids = 0;
                int glasses = 0;
                for (int id = 0; id < size; id++) {
                    int cls = classOf(READER.valueFor(id));
                    idStamp[id] = stamp;
                    idClass[id] = cls;
                    if (cls == SOLID) {
                        solids++;
                    } else if (cls >= GLASS) {
                        glasses++;
                    }
                }
                if (solids == 0 && glasses == 0) {
                    return;
                }
                if (solids == size) {
                    Arrays.fill(WORDS, -1);
                    return;
                }
            }
            COLLECT.index = 0;
            READER.forEachId(COLLECT);
            return;
        }
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    put(x, y, z, classOf(section.getBlockState(x, y, z)));
                }
            }
        }
    }

    /** One cell of the scanned section, by its class. */
    private static void put(int x, int y, int z, int cls) {
        if (cls == OPEN) {
            return;
        }
        int word = (x >> 2) + 4 * ((y >> 1) + 8 * (z >> 2));
        int bit = 1 << ((x & 3) + ((z & 3) << 2) + ((y & 1) << 4));
        if (cls == SOLID) {
            WORDS[word] |= bit;
            return;
        }
        GLASS_WORDS[word] |= bit;
        // RGBA bytes in texel order (x, then y, then z); the other cells are never read.
        tintUpload.putInt((x + 16 * (y + 16 * z)) * 4, cls & 0xFFFFFF | 0xFF000000);
        int box = scanBox == -1 ? x | y << 4 | z << 8 | x << 12 | y << 16 | z << 20 : scanBox;
        scanBox = Math.min(box & 15, x) | Math.min(box >> 4 & 15, y) << 4 | Math.min(box >> 8 & 15, z) << 8
                | Math.max(box >> 12 & 15, x) << 12 | Math.max(box >> 16 & 15, y) << 16
                | Math.max(box >> 20 & 15, z) << 20;
    }

    /** Storage-order consumer: palette id per block, index = {@code y << 8 | z << 4 | x}. */
    private static final class Collect implements IntConsumer {
        int index;

        @Override
        public void accept(int id) {
            int cls;
            if (id < idStamp.length && idStamp[id] == stamp) {
                cls = idClass[id];
            } else {
                cls = classOf(READER.valueFor(id));
                if (id < idStamp.length) {
                    idStamp[id] = stamp;
                    idClass[id] = cls;
                }
            }
            if (cls != OPEN) {
                int i = index;
                put(i & 15, i >> 8, (i >> 4) & 15, cls);
            }
            index++;
        }
    }

    /** The scanned section: its tints when it holds stained glass, then its words. */
    private static void uploadSection(int sx, int sy, int sz) {
        if (scanBox != -1) {
            if (tintTexture == 0) {
                createTint();
            }
            // Before the glass bits: a set bit always has its tint.
            tintUpload.clear();
            com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.texSubImage3D(15, tintTexture, (sx & (SX - 1)) * 16,
                    (sy & (SY - 1)) * 16, (sz & (SZ - 1)) * 16, 16, 16, 16, GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE,
                    tintUpload);
        }
        packWords();
        uploadWords(sx, sy, sz);
    }

    /** {@link #WORDS} (with {@link #GLASS_WORDS} beside them while glass is on) into the upload buffer. */
    private static void packWords() {
        uploadInts.clear();
        if (glass) {
            for (int i = 0; i < WORDS_PER_SECTION; i++) {
                uploadInts.put(WORDS[i]).put(GLASS_WORDS[i]);
            }
        } else {
            uploadInts.put(WORDS);
        }
    }

    private static void uploadWords(int sx, int sy, int sz) {
        upload.clear();
        upload.limit(WORDS_PER_SECTION * (glass ? 8 : 4));
        // Word coordinates: x (sx & 7) * 4, y (sy & 3) * 8, z (sz & 7) * 4.
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.texSubImage3D(15, texture, (sx & (SX - 1)) * 4, (sy & (SY - 1)) * 8,
                (sz & (SZ - 1)) * 4, 4, 8, 4, glass ? GL30C.GL_RG_INTEGER : GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_INT,
                upload);
    }

    /** The whole volume back to unknown: solid, without glass. */
    private static void clearUnknown() {
        try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
            org.lwjgl.opengl.GL44C.glClearTexImage(texture, 0, glass ? GL30C.GL_RG_INTEGER : GL30C.GL_RED_INTEGER,
                    GL11C.GL_UNSIGNED_INT, stack.ints(-1, 0));
        }
    }

    /** A 3D texture on unit 15 with nearest filtering and no mipmaps (complete for integer and tint reads). */
    private static int allocate(String name, int internalFormat, int x, int y, int z, int format, int type) {
        int id = GpuResources.texture(name);
        int previousUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
        int previous = GL11C.glGetInteger(GL12C.GL_TEXTURE_BINDING_3D);
        GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, id);
        // An integer texture must be NEAREST with no mipmaps, or it is incomplete and reads 0.
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL12C.GL_TEXTURE_MAX_LEVEL, 0);
        GlCalls.texImage3D(GL12C.GL_TEXTURE_3D, 0, internalFormat, x, y, z, 0, format, type, (ByteBuffer) null);
        GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, previous);
        GL13C.glActiveTexture(previousUnit);
        return id;
    }

    private static void createTint() {
        tintTexture = allocate("Lumis stained glass tint", GL11C.GL_RGBA8, 128, 64, 128, GL11C.GL_RGBA,
                GL11C.GL_UNSIGNED_BYTE);
        GpuResources.textureBytes(tintTexture, 128L * 64 * 128 * 4);
        Lumis.LOGGER.info("[Lumis] Stained glass near: tint volume on (4 MB)");
    }

    private static void create() {
        glass = glassActive();
        texture = allocate("Lumis sun occupancy", glass ? GL30C.GL_RG32UI : GL30C.GL_R32UI, 32, 32, 32,
                glass ? GL30C.GL_RG_INTEGER : GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_INT);
        clearUnknown();
        GpuResources.textureBytes(texture, 32L * 32 * 32 * (glass ? 8 : 4));
        if (upload == null) {
            upload = NativeMemory.alloc(WORDS_PER_SECTION * 8).order(java.nio.ByteOrder.nativeOrder());
            uploadInts = upload.asIntBuffer();
        }
        if (glass && tintUpload == null) {
            tintUpload = NativeMemory.alloc(16 * 16 * 16 * 4).order(java.nio.ByteOrder.nativeOrder());
        }
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        Arrays.fill(SLOT_BOX, -1);
        boxDirty = true;
        windowFor = Long.MIN_VALUE;
        QUEUE.clear();
        scanned = 0;
        logged = false;
        freshlyCreated = true;
        // Block-state ids may differ in the next world, and the glass switch changes the classes.
        classCache = new int[0];
    }

    /** 0.14.0 (TA-8.2): the texture still holds create()'s fill (all solid). */
    private static boolean freshlyCreated;

    /**
     * 0.13.4: the client left a level (lib hook): nothing of it is kept. At shutdown the library has already freed the
     * texture, so it is only forgotten.
     */
    public static void leaveLevel() {
        if (Lumis.stopping) {
            running = false;
            runningLevel = null;
            texture = 0;
            tintTexture = 0;
            QUEUE.clear();
            return;
        }
        release();
    }

    public static void release() {
        running = false;
        runningLevel = null;
        if (texture != 0) {
            GpuResources.deleteTexture(texture);
            texture = 0;
        }
        if (tintTexture != 0) {
            GpuResources.deleteTexture(tintTexture);
            tintTexture = 0;
        }
        QUEUE.clear();
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        windowFor = Long.MIN_VALUE;
        // 0.18.0 (B-025): the upload buffers too (create() makes them again).
        if (upload != null) {
            NativeMemory.free(upload);
            upload = null;
            uploadInts = null;
        }
        if (tintUpload != null) {
            NativeMemory.free(tintUpload);
            tintUpload = null;
        }
    }

    /** For /lumis status. */
    public static String describe() {
        return running ? "on (" + scanned + " sections scanned, " + QUEUE.size() + " queued"
                + (!glass ? "" : tintTexture != 0 ? ", stained glass seen" : ", stained glass on") + ")" : "off";
    }
}
