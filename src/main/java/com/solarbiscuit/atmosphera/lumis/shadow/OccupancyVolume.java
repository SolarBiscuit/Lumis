package com.solarbiscuit.atmosphera.lumis.shadow;

import com.solarbiscuit.atmosphera.lib.feature.AtmosFeature;
import com.solarbiscuit.atmosphera.lib.gpu.FrameUniforms;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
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
import org.lwjgl.system.MemoryUtil;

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
 */
public final class OccupancyVolume {
    public static AtmosFeature feature;
    private static TerrainSamplers.Sampler sampler;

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
    private static ClientLevel runningLevel;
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
    private static byte[] idClass = new byte[256];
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
        MinecraftForge.EVENT_BUS.addListener((ChunkEvent.Load e) -> {
            if (running && e.getLevel().isClientSide() && e.getChunk() instanceof LevelChunk chunk) {
                queueChunk(chunk.getPos().x, chunk.getPos().z);
            }
        });
    }

    /** The texture (0 while off), for the light-shaft march. */
    public static int texture() {
        return running ? texture : 0;
    }

    /** Once per frame, after the sun shadows' update. */
    public static void update(Minecraft mc, boolean shadowsRunning) {
        ClientLevel level = mc.level;
        boolean want = shadowsRunning && level != null && feature.isActive() && sampler.unit() >= 0;
        if (!want || level != runningLevel) {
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
    }

    private static long cameraSection(Minecraft mc) {
        BlockPos pos = mc.gameRenderer.getMainCamera().getBlockPosition();
        return SectionPos.asLong(SectionPos.blockToSectionCoord(pos.getX()), SectionPos.blockToSectionCoord(pos.getY()),
                SectionPos.blockToSectionCoord(pos.getZ()));
    }

    /** A block changed (render thread): its section is rescanned when the change opens or closes it to sunlight. */
    public static void onBlockChanged(BlockPos pos, BlockState oldState, BlockState newState) {
        if (!running || solid(oldState) == solid(newState)) {
            return;
        }
        long key = SectionPos.asLong(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getY()), SectionPos.blockToSectionCoord(pos.getZ()));
        if (SLOT_KEY[slotOf(SectionPos.x(key), SectionPos.y(key), SectionPos.z(key))] == key) {
            QUEUE.add(key);
        }
    }

    /** 0.14.0 (TA-15.2): per block-state id, 0 = not asked yet, 1 = open, 2 = solid. Render thread; reset per level. */
    private static byte[] solidCache = new byte[0];

    private static boolean solid(BlockState state) {
        int id = net.minecraft.world.level.block.Block.getId(state);
        byte[] cache = solidCache;
        if (id >= 0 && id < cache.length && cache[id] != 0) {
            return cache[id] == 2;
        }
        boolean solid;
        try {
            solid = !state.isAir() && !(state.getBlock() instanceof LiquidBlock)
                    && !state.propagatesSkylightDown(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
        } catch (RuntimeException e) {
            // A modded block that needs a real level to answer: solid, as an unscanned section.
            solid = true;
        }
        if (id >= 0) {
            if (id >= cache.length) {
                cache = Arrays.copyOf(cache, Math.max(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.size(), id + 1));
                solidCache = cache;
            }
            cache[id] = (byte) (solid ? 2 : 1);
        }
        return solid;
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
            try (org.lwjgl.system.MemoryStack stack = org.lwjgl.system.MemoryStack.stackPush()) {
                org.lwjgl.opengl.GL44C.glClearTexImage(texture, 0, GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_INT,
                        stack.ints(-1));
            }
        }
        freshlyCreated = false;
        if (whole) {
            Arrays.fill(WORDS, -1);
        }
        for (int z = z0; z < z0 + SZ; z++) {
            for (int y = y0; y < y0 + SY; y++) {
                for (int x = x0; x < x0 + SX; x++) {
                    long key = SectionPos.asLong(x, y, z);
                    int slot = slotOf(x, y, z);
                    if (SLOT_KEY[slot] != key) {
                        SLOT_KEY[slot] = key;
                        // Unknown until scanned: solid, the horizon map's own answer.
                        if (!whole) {
                            Arrays.fill(WORDS, -1);
                            uploadSection(x, y, z);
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
            uploads++;
            scanned++;
        }
        if (!logged && scanned >= SLOTS) {
            logged = true;
            Lumis.LOGGER.info("[Lumis] Sun occupancy volume filled ({} sections, 128 KB)", scanned);
        }
    }

    /** One section's words into {@link #WORDS}. */
    private static void scan(LevelChunkSection section) {
        Arrays.fill(WORDS, 0);
        if (section == null || section.hasOnlyAir()) {
            return;
        }
        if (READER.bind(section)) {
            int size = READER.paletteSize();
            if (size > idStamp.length) {
                int grown = Math.max(size, idStamp.length * 2);
                idStamp = new int[grown];
                idClass = new byte[grown];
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
                for (int id = 0; id < size; id++) {
                    boolean solid = solid(READER.valueFor(id));
                    idStamp[id] = stamp;
                    idClass[id] = (byte) (solid ? 1 : 0);
                    if (solid) {
                        solids++;
                    }
                }
                if (solids == 0) {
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
                    if (solid(section.getBlockState(x, y, z))) {
                        set(x, y, z);
                    }
                }
            }
        }
    }

    private static void set(int x, int y, int z) {
        WORDS[(x >> 2) + 4 * ((y >> 1) + 8 * (z >> 2))] |= 1 << ((x & 3) + ((z & 3) << 2) + ((y & 1) << 4));
    }

    /** Storage-order consumer: palette id per block, index = {@code y << 8 | z << 4 | x}. */
    private static final class Collect implements IntConsumer {
        int index;

        @Override
        public void accept(int id) {
            boolean solid;
            if (id < idStamp.length && idStamp[id] == stamp) {
                solid = idClass[id] != 0;
            } else {
                solid = solid(READER.valueFor(id));
                if (id < idStamp.length) {
                    idStamp[id] = stamp;
                    idClass[id] = (byte) (solid ? 1 : 0);
                }
            }
            if (solid) {
                int i = index;
                set(i & 15, i >> 8, (i >> 4) & 15);
            }
            index++;
        }
    }

    private static void uploadSection(int sx, int sy, int sz) {
        uploadInts.clear();
        uploadInts.put(WORDS);
        upload.clear();
        upload.limit(WORDS_PER_SECTION * 4);
        // Word coordinates: x (sx & 7) * 4, y (sy & 3) * 8, z (sz & 7) * 4.
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.texSubImage3D(15, texture, (sx & (SX - 1)) * 4, (sy & (SY - 1)) * 8,
                (sz & (SZ - 1)) * 4, 4, 8, 4, GL30C.GL_RED_INTEGER, GL11C.GL_UNSIGNED_INT, upload);
    }

    private static void create() {
        texture = GpuResources.texture("Lumis sun occupancy");
        int previousUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
        int previous = GL11C.glGetInteger(GL12C.GL_TEXTURE_BINDING_3D);
        GL11C.glBindTexture(GL12C.GL_TEXTURE_3D, texture);
        // An integer texture must be NEAREST with no mipmaps, or it is incomplete and reads 0.
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_NEAREST);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL12C.GL_TEXTURE_MAX_LEVEL, 0);
        ByteBuffer ones = MemoryUtil.memAlloc(32 * 32 * 32 * 4);
        MemoryUtil.memSet(ones, 0xFF);
        GL12C.glTexImage3D(GL12C.GL_TEXTURE_3D, 0, GL30C.GL_R32UI, 32, 32, 32, 0, GL30C.GL_RED_INTEGER,
                GL11C.GL_UNSIGNED_INT, ones);
        MemoryUtil.memFree(ones);
        GL11C.glBindTexture(GL12C.GL_TEXTURE_3D, previous);
        GL13C.glActiveTexture(previousUnit);
        if (upload == null) {
            upload = MemoryUtil.memAlloc(WORDS_PER_SECTION * 4).order(java.nio.ByteOrder.nativeOrder());
            uploadInts = upload.asIntBuffer();
        }
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        windowFor = Long.MIN_VALUE;
        QUEUE.clear();
        scanned = 0;
        logged = false;
        freshlyCreated = true;
        // Block-state ids may differ in the next world.
        solidCache = new byte[0];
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
        QUEUE.clear();
        Arrays.fill(SLOT_KEY, Long.MIN_VALUE);
        windowFor = Long.MIN_VALUE;
    }

    /** For /lumis status. */
    public static String describe() {
        return running ? "on (" + scanned + " sections scanned, " + QUEUE.size() + " queued)" : "off";
    }
}
