package com.solarbiscuit.atmosphera.lumis.color;

import com.solarbiscuit.atmosphera.lib.gpu.GlCalls;
import com.solarbiscuit.atmosphera.lib.gpu.GpuResources;
import com.solarbiscuit.atmosphera.lib.gpu.NativeMemory;
import com.solarbiscuit.atmosphera.lumis.Lumis;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.DataLayer;
import org.lwjgl.opengl.GL11C;
import org.lwjgl.opengl.GL12C;
import org.lwjgl.opengl.GL13C;
import org.lwjgl.opengl.GL30C;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The block-light colour around the camera: a toroidal RGBA8 3D texture, one texel per block, addressed by world
 * position with {@code REPEAT} wrapping (no origin uniform needed). Each texel holds the chroma of the light reaching
 * that block, premultiplied by a coverage weight: {@code rg = w × (chroma / 4 + 0.5)}, {@code b = w}, so linear
 * filtering blends only lit cells, and {@code a = w × level / 15} (the static block light). Unlit cells are 0. A CPU
 * copy of every uploaded section serves entity, block-entity and held-item lookups ({@link #sample}).
 * <p>
 * The window is whole chunk sections around the camera's section. A section is (re)computed on a {@code lumis-light}
 * worker when it enters the window, when its block light changes (light updates on the client) or when emitters near
 * it change; the result is uploaded on the render thread within a budget.
 * <p>
 * Per lit cell, the colour is a mix of the emitters whose light reaches it (at most 64 per section, those reaching
 * furthest in), each weighted by the level it arrives with. Reach is a flood fill through the game's own block light,
 * so walls stop colour exactly where they stop light (see {@link #compute}).
 * <p>
 * Allocation-free in steady state (0.5.8): jobs, their arrays, the block-light copies and the section buffers are
 * pooled, and jobs travel between the render thread and the workers through two fixed-size queues.
 * <p>
 * Dark light (0.8.1): emitters marked {@link EmitterColors#DARK} (Additional Lanterns' black lanterns) count with a
 * neutral colour and also add their weight to a darkness share per cell, kept in a second, R8 volume of the same
 * size ({@code r = share}, 0 where unlit, like rg/b). It is allocated the first time a section with dark light is
 * computed, so worlds without black lanterns never pay for it.
 */
final class HueVolume {
    private static final int MAX_EMITTERS = 64;
    private static final int UPLOAD_BUDGET = 32;
    private static final int SCHEDULE_BUDGET = 64;
    /** Jobs in existence at most (pooled); scheduling waits a frame when all are in flight. */
    private static final int MAX_JOBS = 256;
    private static final int SECTION_BYTES = 16 * 16 * 16 * 4;
    private static final int LAYER_BYTES = 2048;
    private static final int WORKERS = 2;

    /** Sized for the HIGH window (2048 sections) so it never shrinks and regrows while the volume refills. */
    private static final LongLinkedOpenHashSet DIRTY = new LongLinkedOpenHashSet(4096);

    /** Render thread → workers, and back. Both hold at most {@link #MAX_JOBS}, so offers never fail. */
    private static final ArrayBlockingQueue<Job> WORK = new ArrayBlockingQueue<>(MAX_JOBS);
    private static final ArrayBlockingQueue<Job> DONE = new ArrayBlockingQueue<>(MAX_JOBS);
    /** Pools, render thread only. */
    private static final ArrayDeque<Job> FREE_JOBS = new ArrayDeque<>();
    private static final ArrayDeque<byte[]> FREE_LAYERS = new ArrayDeque<>();
    private static final ArrayDeque<Batch> FREE_BATCHES = new ArrayDeque<>();
    private static int jobsCreated;
    private static boolean workersStarted;
    private static final int MAX_FREE_LAYERS = 1024;
    /** 0.14.0 (TA-11.4): drop the pools once every job is back from the workers (after leaving a level). */
    private static boolean dropPoolsPending;

    private static int texture;
    private static int sizeXZ;
    private static int sizeY;
    private static int nxz;
    private static int ny;
    /** Section stored in each slot (Long.MIN_VALUE = none) and the job generation the slot waits for. */
    private static long[] owner;
    private static int[] generation;
    /** Job generations are unique for the whole session, so results of a released volume never match. */
    private static int nextGeneration;
    private static boolean[] nonZero;
    /** Slots holding colour (render thread): the mist glow only runs while some exist. */
    private static int nonZeroCount;
    /** CPU copy of each slot's texels as uploaded (null = all zero), for {@link #sample}. */
    private static byte[][] cpu;
    /**
     * 0.14.0 (TA-7): the section whose result {@link #cpu} holds per slot. {@link #owner} changes when a job is
     * scheduled, while the CPU copy still holds the previous section until the result arrives.
     */
    private static long[] uploadedOwner;
    private static int centreX = Integer.MIN_VALUE;
    private static int centreY;
    private static int centreZ;
    private static ByteBuffer upload;
    /** Darkness volume (0.8.1): R8, allocated on the first dark section; its CPU copies and which slots hold any. */
    private static int dimTexture;
    private static byte[][] cpuDim;
    private static boolean[] dimNonZero;
    private static ByteBuffer uploadDim;
    /** Darkness share at the last {@link #sample} position (0..1). */
    static float sampledDim;

    /** One section's work, reused. Fields are written by the render thread before {@code WORK.offer}, and by the
     * worker before {@code DONE.offer}; the queues order those writes. */
    private static final class Job {
        int slot;
        int generation;
        final byte[][] layers = new byte[27][];
        final int[] emitters = new int[MAX_EMITTERS * 6];
        final int[] score = new int[MAX_EMITTERS];
        int count;
        /** Layer copies of the frame this job was scheduled in (null for jobs with nothing to compute). */
        Batch batch;
        /** Output texels; swapped with the slot's CPU copy when the result is taken, so buffers circulate. */
        byte[] out;
        boolean lit;
        /** Darkness share per texel (0.8.1), valid when {@link #dark}; swapped with the slot's CPU copy like out. */
        byte[] outDim;
        boolean dark;
    }

    /** The block-light copies made in one frame, shared by that frame's jobs; recycled when all of them are done. */
    private static final class Batch {
        final ArrayList<byte[]> copies = new ArrayList<>();
        int pending;
        boolean open;
    }

    /** Copies of block-light layers made this frame (sections are shared by neighbouring jobs). */
    private static final Long2ObjectOpenHashMap<byte[]> FRAME_LAYERS = new Long2ObjectOpenHashMap<>();
    private static final byte[] NO_LIGHT = new byte[0];
    private static Batch frameBatch;

    private HueVolume() {
    }

    static int texture() {
        return texture;
    }

    static boolean allocated() {
        return texture != 0;
    }

    /** The darkness volume, or 0 while no dark light has been seen (samplers then read 0). */
    static int dimTexture() {
        return dimTexture;
    }

    static int sizeXZ() {
        return sizeXZ;
    }

    static int sizeY() {
        return sizeY;
    }

    /** (Re)allocates for a window of {@code xz × y × xz} blocks (powers of two, multiples of 16). Render thread. */
    static void ensure(int xz, int y) {
        if (texture != 0 && xz == sizeXZ && y == sizeY) {
            return;
        }
        release();
        sizeXZ = xz;
        sizeY = y;
        nxz = xz / 16;
        ny = y / 16;
        int slots = nxz * nxz * ny;
        owner = new long[slots];
        Arrays.fill(owner, Long.MIN_VALUE);
        generation = new int[slots];
        nonZero = new boolean[slots];
        nonZeroCount = 0;
        cpu = new byte[slots][];
        uploadedOwner = new long[slots];
        Arrays.fill(uploadedOwner, Long.MIN_VALUE);
        cpuDim = new byte[slots][];
        dimNonZero = new boolean[slots];
        texture = GpuResources.texture("Lumis light colour");
        int previousUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
        int previous = GL11C.glGetInteger(GL12C.GL_TEXTURE_BINDING_3D);
        GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, texture);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_WRAP_S, GL11C.GL_REPEAT);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_WRAP_T, GL11C.GL_REPEAT);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL12C.GL_TEXTURE_WRAP_R, GL11C.GL_REPEAT);
        // Texture x/y/z = world x/y/z, so the shader samples (x, y, z) / (sizeXZ, sizeY, sizeXZ).
        beginUnpack();
        try {
            allocateZeroed3D(texture, GL11C.GL_RGBA8, GL11C.GL_RGBA, 4);
        } finally {
            endUnpack();
        }
        GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, previous);
        GL13C.glActiveTexture(previousUnit);
        GpuResources.textureBytes(texture, (long) xz * y * xz * 4);
        if (upload == null) {
            upload = NativeMemory.alloc(SECTION_BYTES);
        }
        startWorkers();
        centreX = Integer.MIN_VALUE;
    }

    private static void startWorkers() {
        if (workersStarted) {
            return;
        }
        workersStarted = true;
        for (int i = 0; i < WORKERS; i++) {
            Thread t = new Thread(HueVolume::workLoop, "lumis-light");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            t.start();
        }
    }

    private static volatile boolean workerFailureLogged;

    private static void workLoop() {
        while (true) {
            Job job;
            try {
                job = WORK.take();
            } catch (InterruptedException e) {
                return;
            }
            try {
                long t0 = System.nanoTime();
                compute(job);
                JOB_NS.addAndGet(System.nanoTime() - t0);
                JOBS.incrementAndGet();
            } catch (Throwable t) {
                job.lit = false;
                if (!workerFailureLogged) {
                    workerFailureLogged = true;
                    Lumis.LOGGER.error("Light colour: a section failed to compute; it stays uncoloured", t);
                }
            }
            DONE.offer(job);
        }
    }

    static int nonZeroCount() {
        return texture == 0 ? 0 : nonZeroCount;
    }

    static void release() {
        nonZeroCount = 0;
        if (texture != 0) {
            GpuResources.deleteTexture(texture);
            texture = 0;
        }
        if (dimTexture != 0) {
            GpuResources.deleteTexture(dimTexture);
            dimTexture = 0;
        }
        cpuDim = null;
        dimNonZero = null;
        // Jobs still on the workers come back later and are recycled by the next drain (their generation is stale).
        drainDone(0);
        closeFrameBatch();
        DIRTY.clear();
        owner = null;
        cpu = null;
        uploadedOwner = null;
        centreX = Integer.MIN_VALUE;
    }

    /**
     * 0.14.0 (TA-11.4): after leaving a level, frees the pooled jobs, layer copies and batches (about 2 MB on HIGH)
     * once no job is on the workers. Render thread; call {@link #idle} until it is done.
     */
    static void dropPools() {
        dropPoolsPending = true;
        idle();
    }

    /** Render thread, while the volume is off: takes back finished jobs and finishes a pending {@link #dropPools}. */
    static void idle() {
        drainDone(0);
        if (dropPoolsPending && texture == 0 && FREE_JOBS.size() == jobsCreated) {
            dropPoolsPending = false;
            FREE_JOBS.clear();
            jobsCreated = 0;
            FREE_LAYERS.clear();
            FREE_BATCHES.clear();
        }
    }

    /** Light or emitters changed in this section (and so possibly its colour). */
    static void markDirty(int sx, int sy, int sz) {
        // 0.14.0 (TA-3a): only sections in the window (the window move queues the others when they enter it).
        if (texture != 0 && centreX != Integer.MIN_VALUE && inWindow(sx, sy, sz)) {
            DIRTY.add(SectionPos.asLong(sx, sy, sz));
        }
    }

    /** Marks a section and its 26 neighbours (emitters reach up to 15 blocks). */
    static void markAround(int sx, int sy, int sz) {
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    markDirty(sx + dx, sy + dy, sz + dz);
                }
            }
        }
    }

    /**
     * Once per frame: follows the camera, schedules dirty sections, uploads finished ones. Render thread. The window is
     * centred on the section boundary nearest the camera, so the camera is never more than 8 blocks off-centre.
     */
    static void update(ClientLevel level, int camX, int camY, int camZ) {
        if (texture == 0) {
            return;
        }
        int camSectionX = Math.floorDiv(camX + 8, 16);
        int camSectionY = Math.floorDiv(camY + 8, 16);
        int camSectionZ = Math.floorDiv(camZ + 8, 16);
        if (camSectionX != centreX || camSectionY != centreY || camSectionZ != centreZ) {
            centreX = camSectionX;
            centreY = camSectionY;
            centreZ = camSectionZ;
            // Every window section whose slot holds another section (or nothing yet) needs computing.
            for (int y = 0; y < ny; y++) {
                for (int z = 0; z < nxz; z++) {
                    for (int x = 0; x < nxz; x++) {
                        int sx = centreX - nxz / 2 + x;
                        int sy = centreY - ny / 2 + y;
                        int sz = centreZ - nxz / 2 + z;
                        long key = SectionPos.asLong(sx, sy, sz);
                        if (owner[slot(sx, sy, sz)] != key) {
                            DIRTY.add(key);
                        }
                    }
                }
            }
        }
        closeFrameBatch();
        int scheduled = 0;
        while (!DIRTY.isEmpty() && scheduled < SCHEDULE_BUDGET) {
            long key = DIRTY.firstLong();
            int sx = SectionPos.x(key);
            int sy = SectionPos.y(key);
            int sz = SectionPos.z(key);
            if (!inWindow(sx, sy, sz)) {
                DIRTY.removeFirstLong();
                continue;
            }
            Job job = takeJob();
            if (job == null) {
                // Every job is in flight: the section stays queued for the next frame.
                break;
            }
            DIRTY.removeFirstLong();
            schedule(level, job, key, sx, sy, sz);
            scheduled++;
        }
        drainDone(UPLOAD_BUDGET);
    }

    private static Job takeJob() {
        Job job = FREE_JOBS.poll();
        if (job == null && jobsCreated < MAX_JOBS) {
            jobsCreated++;
            job = new Job();
        }
        return job;
    }

    /**
     * Takes finished jobs: uploads current results (at most {@code budget}; 0 = recycle only, no uploads) and returns
     * every job, its layer copies and its spare buffer to the pools. Render thread.
     */
    private static void drainDone(int budget) {
        // 0.15.5: the upload batch is closed whatever happens in it (an exception left it open for every mod).
        try {
            drainJobs(budget);
        } finally {
            endUnpack();
        }
    }

    private static void drainJobs(int budget) {
        int uploaded = 0;
        Job job;
        while ((budget == 0 || uploaded < budget) && (job = DONE.poll()) != null) {
            Batch batch = job.batch;
            if (batch != null) {
                job.batch = null;
                if (--batch.pending == 0 && !batch.open) {
                    recycle(batch);
                }
            }
            Arrays.fill(job.layers, null);
            int slot = job.slot;
            // 0.13.2: a job scheduled before the volume was released and made smaller (colour quality lowered) can
            // come back with a slot past the new arrays; it was read before its generation was compared, and threw.
            if (budget > 0 && owner != null && slot < generation.length && generation[slot] == job.generation) {
                boolean zero = !job.lit;
                if (!zero || nonZero[slot]) {
                    if (uploaded == 0) {
                        beginUnpack();
                    }
                    uploadSlot(slot, zero ? null : job.out);
                    uploaded++;
                }
                if (nonZero[slot] == zero) {
                    nonZeroCount += zero ? -1 : 1;
                }
                nonZero[slot] = !zero;
                if (!zero) {
                    // The job's buffer becomes the slot's CPU copy; the old copy becomes the job's next buffer.
                    byte[] old = cpu[slot];
                    cpu[slot] = job.out;
                    job.out = old;
                } else {
                    cpu[slot] = null;
                }
                uploadedOwner[slot] = owner[slot];
                // Darkness (0.8.1): allocated on the first dark section; a slot that stops being dark is cleared.
                boolean dark = !zero && job.dark;
                if (dark && dimTexture == 0 || dimTexture != 0 && (dark || dimNonZero[slot])) {
                    // Inside this drain's upload batch (Uploads batches do not nest; 0.8.1 opened a second one in
                    // allocateDim and stopped the game on the first black lantern).
                    if (uploaded == 0) {
                        beginUnpack();
                    }
                    if (dimTexture == 0) {
                        allocateDim();
                    }
                    uploadDimSlot(slot, dark ? job.outDim : null);
                    uploaded++; // 0.18.1 (AP-10): counts towards the budget (was free after a color upload)
                    dimNonZero[slot] = dark;
                    if (dark) {
                        byte[] old = cpuDim[slot];
                        cpuDim[slot] = job.outDim;
                        // 0.14.0 (TA-11.3): null until the job meets dark light (allocated by compute).
                        job.outDim = old;
                    } else {
                        cpuDim[slot] = null;
                    }
                }
            }
            FREE_JOBS.push(job);
        }
    }

    /** Ends this frame's layer sharing; the copies return to the pool once its jobs are done. */
    private static void closeFrameBatch() {
        FRAME_LAYERS.clear();
        Batch batch = frameBatch;
        frameBatch = null;
        if (batch != null) {
            batch.open = false;
            if (batch.pending == 0) {
                recycle(batch);
            }
        }
    }

    private static void recycle(Batch batch) {
        for (int i = 0; i < batch.copies.size(); i++) {
            // 0.14.0 (TA-11.4): at most 2 MB of spare layer copies.
            if (FREE_LAYERS.size() < MAX_FREE_LAYERS) {
                FREE_LAYERS.push(batch.copies.get(i));
            }
        }
        batch.copies.clear();
        FREE_BATCHES.push(batch);
    }


    /**
     * Tight client-memory unpacking for our uploads. Vanilla leaves row length and skips set by its texture uploads,
     * and with them the driver reads past our 16 KB buffer (an access violation inside the AMD driver in testing).
     */
    static void beginUnpack() {
        // Lib 0.3.23: one query per batch (the unpack buffer); the unpack values are left at the GL defaults.
        com.solarbiscuit.atmosphera.lib.gpu.Uploads.begin(4);
    }

    /** Closes the batch; nothing when none is open. */
    static void endUnpack() {
        com.solarbiscuit.atmosphera.lib.gpu.Uploads.end();
    }

    private static boolean inWindow(int sx, int sy, int sz) {
        return sx >= centreX - nxz / 2 && sx < centreX + nxz / 2
                && sz >= centreZ - nxz / 2 && sz < centreZ + nxz / 2
                && sy >= centreY - ny / 2 && sy < centreY + ny / 2;
    }

    private static int slot(int sx, int sy, int sz) {
        return ((sy & (ny - 1)) * nxz + (sz & (nxz - 1))) * nxz + (sx & (nxz - 1));
    }

    private static void schedule(ClientLevel level, Job job, long key, int sx, int sy, int sz) {
        int slot = slot(sx, sy, sz);
        owner[slot] = key;
        int gen = ++nextGeneration;
        generation[slot] = gen;
        job.slot = slot;
        job.generation = gen;
        job.lit = false;
        job.count = 0;
        // The frame's shared layer copies; the section's own copy comes first (one light-engine read per section and
        // frame: with Solix every read clones the layer).
        Batch batch = frameBatch;
        if (batch == null) {
            batch = FREE_BATCHES.poll();
            if (batch == null) {
                batch = new Batch();
            }
            batch.open = true;
            batch.pending = 0;
            frameBatch = batch;
        }
        if (lightCopy(level, batch, sx, sy, sz) == null) {
            // No block light: nothing to colour.
            DONE.offer(job);
            return;
        }
        // Candidate emitters from this section and its neighbours (light reaches at most 15 blocks).
        int[] emitters = job.emitters;
        int[] score = job.score;
        int count = 0;
        // 0.13.8: the weakest candidate once the list is full (-1: find it again); only a replacement moves it.
        int weakest = -1;
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int[] list = EmitterIndex.get(sx + dx, sy + dy, sz + dz);
                    for (int packed : list) {
                        int local = packed & 0xFFF;
                        int lvl = (packed >>> 12) & 0xF;
                        int ex = dx * 16 + (local & 15);
                        int ey = dy * 16 + (local >>> 8);
                        int ez = dz * 16 + ((local >>> 4) & 15);
                        // Light left when it reaches the section's box.
                        int reach = lvl - (out(ex) + out(ey) + out(ez));
                        if (reach <= 0) {
                            continue;
                        }
                        int at;
                        if (count < MAX_EMITTERS) {
                            at = count++;
                        } else {
                            // Full: replace the weakest candidate if this one reaches further in.
                            if (weakest < 0) {
                                weakest = 0;
                                for (int i = 1; i < MAX_EMITTERS; i++) {
                                    if (score[i] < score[weakest]) {
                                        weakest = i;
                                    }
                                }
                            }
                            at = weakest;
                            if (score[at] >= reach) {
                                continue;
                            }
                            weakest = -1;
                        }
                        score[at] = reach;
                        int chroma = packed >>> 16;
                        emitters[at * 6] = ex;
                        emitters[at * 6 + 1] = ey;
                        emitters[at * 6 + 2] = ez;
                        emitters[at * 6 + 3] = lvl;
                        emitters[at * 6 + 4] = (byte) (chroma >>> 8);
                        emitters[at * 6 + 5] = (byte) chroma;
                    }
                }
            }
        }
        if (count == 0) {
            DONE.offer(job);
            return;
        }
        job.count = count;
        // Block light of the 27 sections (copies), shared by the jobs scheduled in this frame.
        for (int dy = -1; dy <= 1; dy++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    job.layers[((dy + 1) * 3 + dz + 1) * 3 + dx + 1] = lightCopy(level, batch, sx + dx, sy + dy, sz + dz);
                }
            }
        }
        batch.pending++;
        job.batch = batch;
        if (job.out == null) {
            job.out = new byte[SECTION_BYTES];
        }
        WORK.offer(job);
    }

    private static byte[] lightCopy(ClientLevel level, Batch batch, int sx, int sy, int sz) {
        long key = SectionPos.asLong(sx, sy, sz);
        byte[] copy = FRAME_LAYERS.get(key);
        if (copy == null) {
            DataLayer layer = level.getLightEngine().getLayerListener(LightLayer.BLOCK).getDataLayerData(SectionPos.of(sx, sy, sz));
            if (layer == null || layer.isDefinitelyFilledWith(0)) {
                copy = NO_LIGHT;
            } else {
                copy = FREE_LAYERS.poll();
                if (copy == null) {
                    copy = new byte[LAYER_BYTES];
                }
                System.arraycopy(layer.getData(), 0, copy, 0, LAYER_BYTES);
                batch.copies.add(copy);
            }
            FRAME_LAYERS.put(key, copy);
        }
        return copy == NO_LIGHT ? null : copy;
    }

    /** Blocks outside the 0..15 box along one axis (0 inside). */
    private static int out(int v) {
        return v < 0 ? -v : v > 15 ? v - 15 : 0;
    }

    /**
     * Region of a job: the target section and its 26 neighbours (48 blocks per side) plus a one-block border of
     * zero light, so the flood fill reads neighbours without bounds checks: 50 per side, block (x, y, z) relative to
     * the target section's origin at index {@code ((y + 17) * R + z + 17) * R + x + 17}.
     */
    private static final int R = 50;
    private static final int REGION = R * R * R;
    private static final int[] STEP = {1, -1, R, -R, R * R, -R * R};
    /** Per region cell: blocks (Manhattan) to the target section's box, 0 inside it (capped at 127). */
    private static final byte[] DIST = new byte[REGION];
    /** Per region cell: its texel index in the target section ({@code z << 8 | y << 4 | x}), or -1 outside. */
    private static final short[] TARGET = new short[REGION];
    /**
     * 0.13.10 (LT-3): a flood step reaches a neighbour with at most level 14 ({@code min(level - 1, actual)}, emitters
     * are 4-bit), and is dropped when that is not above the neighbour's {@link #DIST}. So a cell with DIST of 14 or more
     * never passes light on whatever its block light is, and need not be unpacked (the scratch keeps an older value).
     */
    private static final int READ_DIST = 14;
    private static final byte[] ROW_FROM = new byte[27 * 256];
    private static final byte[] ROW_TO = new byte[27 * 256];

    static {
        for (int y = 0; y < R; y++) {
            for (int z = 0; z < R; z++) {
                for (int x = 0; x < R; x++) {
                    int i = (y * R + z) * R + x;
                    int d = out(x - 17) + out(y - 17) + out(z - 17);
                    DIST[i] = (byte) Math.min(127, d);
                    TARGET[i] = d == 0 ? (short) (((z - 17) << 4 | (y - 17)) << 4 | (x - 17)) : -1;
                }
            }
        }
        // 0.13.10 (LT-3): per unpacked row, the x range whose cells can still pass light on (DIST < 14).
        for (int layer = 0; layer < 27; layer++) {
            int sy = layer / 9;
            int sz = layer / 3 % 3;
            int sx = layer % 3;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    int row = ((sy * 16 + y + 1) * R + sz * 16 + z + 1) * R + sx * 16 + 1;
                    int from = 16;
                    int to = 0;
                    for (int x = 0; x < 16; x++) {
                        if (DIST[row + x] < READ_DIST) {
                            from = Math.min(from, x);
                            to = x + 1;
                        }
                    }
                    int ri = layer << 8 | y << 4 | z;
                    ROW_FROM[ri] = (byte) Math.min(from, to);
                    ROW_TO[ri] = (byte) to;
                }
            }
        }
    }

    /** Per worker thread scratch. */
    private static final class Scratch {
        final byte[] actual = new byte[REGION];
        final byte[] level = new byte[REGION];
        final int[] stamp = new int[REGION];
        final int[] queue = new int[1 << 18];
        /** 0.14.0 (TA-11.2): target-section cells only, each listed once per emitter (was REGION long). */
        final int[] visited = new int[4096];
        final float[] sumW = new float[4096];
        final float[] sumCo = new float[4096];
        final float[] sumCg = new float[4096];
        final float[] sumDark = new float[4096];
        /** LR-12: the lights of a merged flood, brightest first; and the dev check's per-light result. */
        final int[] order = new int[MAX_EMITTERS];
        final byte[] checkOut = new byte[SECTION_BYTES];
        int counter;
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /**
     * Worker thread: fills {@code job.out} with the section's texels and sets {@code job.lit}, false when no cell has
     * a colour.
     * <p>
     * Each candidate emitter's light is flood-filled through the <em>game's own block light</em> of the 27 sections:
     * from the emitter, every step loses one level and can never exceed the light the game measured in that block
     * ({@code min(level − 1, actual)}). Opaque blocks hold no block light, so light only spreads where the game's light
     * really goes: around corners and over walls, through leaves and glass, never through stone. Every emitter that
     * reaches a cell adds its colour weighted by the level it reaches it with, so where two lights overlap their
     * colours blend gradually instead of meeting at a hard line.
     * <p>
     * Pruning (0.5.8, exact): a cell is only expanded while its level exceeds its distance to the target section
     * ({@link #DIST}). Every step loses at least one level, so light from a cell with {@code level <= distance} can
     * never arrive there; the result is bit-identical to the unpruned fill, 4-7× faster in a standalone benchmark.
     */
    private static void compute(Job job) {
        Scratch s = SCRATCH.get();
        byte[][] layers = job.layers;
        // Expand the 27 block-light layers into one byte per block of the region (the border stays 0).
        byte[] actual = s.actual;
        for (int sy = 0; sy < 3; sy++) {
            for (int sz = 0; sz < 3; sz++) {
                for (int sx = 0; sx < 3; sx++) {
                    int layer = (sy * 3 + sz) * 3 + sx;
                    byte[] data = layers[layer];
                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            int row = ((sy * 16 + y + 1) * R + sz * 16 + z + 1) * R + sx * 16 + 1;
                            // 0.13.10 (LT-3): only the cells that can pass light on (about 30% faster per section
                            // in the 0.13.9 measurement; 365 sections checked against the full unpack, all equal).
                            int ri = layer << 8 | y << 4 | z;
                            int x0 = ROW_FROM[ri];
                            int x1 = ROW_TO[ri];
                            if (data == null) {
                                Arrays.fill(actual, row + x0, row + x1, (byte) 0);
                                continue;
                            }
                            int base = y << 8 | z << 4;
                            for (int x = x0; x < x1; x++) {
                                int li = base | x;
                                actual[row + x] = (byte) ((data[li >> 1] >> ((li & 1) << 2)) & 15);
                            }
                        }
                    }
                }
            }
        }
        boolean merged = sameColor(job);
        if (job.count > 1) {
            MULTI_JOBS.incrementAndGet();
        }
        if (merged) {
            MERGED_JOBS.incrementAndGet();
            if (CHECK) {
                check(job, s);
                return;
            }
        }
        boolean anyDark = !(merged && floodMerged(job, s)) && floodEach(job, s);
        finish(job, s, anyDark);
    }

    private static volatile boolean warnedQueue;

    /** One flood per light (the path since 0.5.3); returns whether a dark light reached the section. */
    private static boolean floodEach(Job job, Scratch s) {
        byte[] actual = s.actual;
        Arrays.fill(s.sumW, 0f);
        Arrays.fill(s.sumCo, 0f);
        Arrays.fill(s.sumCg, 0f);
        Arrays.fill(s.sumDark, 0f);
        boolean anyDark = false;
        int[] e = job.emitters;
        byte[] level = s.level;
        int[] stamp = s.stamp;
        int[] queue = s.queue;
        int[] visited = s.visited;
        int mask = queue.length - 1;
        for (int i = 0; i < job.count; i++) {
            int o = i * 6;
            int ex = e[o] + 17;
            int ey = e[o + 1] + 17;
            int ez = e[o + 2] + 17;
            if (ex < 1 || ey < 1 || ez < 1 || ex > R - 2 || ey > R - 2 || ez > R - 2) {
                continue;
            }
            int start = (ey * R + ez) * R + ex;
            if (e[o + 3] <= DIST[start]) {
                continue;
            }
            // 0.14.0 (TA-11.5): restart the stamps before the counter wraps (a stale stamp could match again).
            if (s.counter == Integer.MAX_VALUE) {
                Arrays.fill(stamp, 0);
                s.counter = 0;
            }
            int cur = ++s.counter;
            int head = 0;
            int tail = 0;
            int nVisited = 0;
            level[start] = (byte) e[o + 3];
            stamp[start] = cur;
            if (TARGET[start] >= 0) {
                visited[nVisited++] = start;
            }
            queue[tail++ & mask] = start;
            while (head != tail) {
                int c = queue[head++ & mask];
                int lv = level[c];
                if (lv <= 1) {
                    continue;
                }
                for (int d = 0; d < 6; d++) {
                    // The border holds 0, so a step never leaves the region.
                    int n = c + STEP[d];
                    int nl = Math.min(lv - 1, actual[n]);
                    if (nl <= DIST[n] || stamp[n] == cur && level[n] >= nl) {
                        continue;
                    }
                    // 0.14.0 (TA-11.1): the first visit is a stamp from an earlier emitter (was a second REGION array).
                    if (stamp[n] != cur && TARGET[n] >= 0) {
                        visited[nVisited++] = n;
                    }
                    stamp[n] = cur;
                    level[n] = (byte) nl;
                    if (tail - head < queue.length) {
                        queue[tail++ & mask] = n;
                    } else if (!warnedQueue) {
                        // 0.18.0 (A-017): the light stops short here; it was dropped without a word.
                        warnedQueue = true;
                        Lumis.LOGGER.warn("Light color: a flood queue ran full; a light's color ends early somewhere (logged once).");
                    }
                }
            }
            // Dark light (0.8.1): the reserved chroma (-128, -128) adds no colour, only darkness.
            boolean dark = e[o + 4] == -128 && e[o + 5] == -128;
            float co = dark ? 0f : e[o + 4] / 63f;
            float cg = dark ? 0f : e[o + 5] / 63f;
            anyDark |= dark;
            for (int v = 0; v < nVisited; v++) {
                int c = visited[v];
                float w = level[c];
                int t = TARGET[c];
                s.sumW[t] += w;
                s.sumCo[t] += w * co;
                s.sumCg[t] += w * cg;
                if (dark) {
                    s.sumDark[t] += w;
                }
            }
        }
        return anyDark;
    }

    /** LR-12: two or more lights, all of one color and none of them dark. */
    private static boolean sameColor(Job job) {
        if (job.count < 2) {
            return false;
        }
        int[] e = job.emitters;
        int co = e[4];
        int cg = e[5];
        if (co == -128 && cg == -128) {
            return false;
        }
        for (int i = 1; i < job.count; i++) {
            if (e[i * 6 + 4] != co || e[i * 6 + 5] != cg) {
                return false;
            }
        }
        return true;
    }

    /**
     * 0.15.8 (LR-12): one flood from all the section's lights at once, when they share one color and none is dark.
     * <p>
     * Each cell keeps the highest level any light reaches it with. A step's level ({@code min(level - 1, actual)}) only
     * grows with the level it starts from, so that maximum is the level the brightest light alone would bring, and a
     * cell is reached exactly when some light reaches it in {@link #floodEach}. With one color, the color of every lit
     * cell is that color whatever the weights, so the section comes out the same (up to float rounding in the
     * weighted mean, at most one step of 255), with one flood instead of up to 64. The lights are seeded brightest
     * first, so few cells are raised twice. Returns false, and the caller floods per light, if the queue overflowed.
     */
    private static boolean floodMerged(Job job, Scratch s) {
        Arrays.fill(s.sumW, 0f);
        Arrays.fill(s.sumCo, 0f);
        Arrays.fill(s.sumCg, 0f);
        Arrays.fill(s.sumDark, 0f);
        byte[] actual = s.actual;
        byte[] level = s.level;
        int[] stamp = s.stamp;
        int[] queue = s.queue;
        int[] visited = s.visited;
        int[] order = s.order;
        int mask = queue.length - 1;
        int[] e = job.emitters;
        int seeds = 0;
        for (int i = 0; i < job.count; i++) {
            int o = i * 6;
            int ex = e[o] + 17;
            int ey = e[o + 1] + 17;
            int ez = e[o + 2] + 17;
            if (ex < 1 || ey < 1 || ez < 1 || ex > R - 2 || ey > R - 2 || ez > R - 2
                    || e[o + 3] <= DIST[(ey * R + ez) * R + ex]) {
                continue;
            }
            int j = seeds++;
            while (j > 0 && e[order[j - 1] * 6 + 3] < e[o + 3]) {
                order[j] = order[j - 1];
                j--;
            }
            order[j] = i;
        }
        if (seeds == 0) {
            return true; // nothing reaches the section: the sums stay zero
        }
        if (s.counter == Integer.MAX_VALUE) {
            Arrays.fill(stamp, 0);
            s.counter = 0;
        }
        int cur = ++s.counter;
        int head = 0;
        int tail = 0;
        int nVisited = 0;
        for (int k = 0; k < seeds; k++) {
            int o = order[k] * 6;
            int start = ((e[o + 1] + 17) * R + e[o + 2] + 17) * R + e[o] + 17;
            if (stamp[start] == cur) {
                continue; // a light in the same block, seeded before, is at least as bright
            }
            stamp[start] = cur;
            level[start] = (byte) e[o + 3];
            if (TARGET[start] >= 0) {
                visited[nVisited++] = start;
            }
            queue[tail++ & mask] = start;
        }
        while (head != tail) {
            int c = queue[head++ & mask];
            int lv = level[c];
            if (lv <= 1) {
                continue;
            }
            for (int d = 0; d < 6; d++) {
                int n = c + STEP[d];
                int nl = Math.min(lv - 1, actual[n]);
                if (nl <= DIST[n] || stamp[n] == cur && level[n] >= nl) {
                    continue;
                }
                if (tail - head >= queue.length) {
                    return false;
                }
                if (stamp[n] != cur && TARGET[n] >= 0) {
                    visited[nVisited++] = n;
                }
                stamp[n] = cur;
                level[n] = (byte) nl;
                queue[tail++ & mask] = n;
            }
        }
        float co = e[order[0] * 6 + 4] / 63f;
        float cg = e[order[0] * 6 + 5] / 63f;
        for (int v = 0; v < nVisited; v++) {
            int c = visited[v];
            float w = level[c];
            int t = TARGET[c];
            s.sumW[t] += w;
            s.sumCo[t] += w * co;
            s.sumCg[t] += w * cg;
        }
        return true;
    }

    /**
     * Dev check ({@code hue_check=true} in atmospheralib-dev.properties): a section that can take the merged flood is
     * computed both ways; the per-light result is kept, and the bytes that differ and both times are counted and logged
     * every 50 sections.
     */
    private static void check(Job job, Scratch s) {
        long t0 = System.nanoTime();
        boolean dark = floodEach(job, s);
        finish(job, s, dark);
        long t1 = System.nanoTime();
        byte[] ref = s.checkOut;
        boolean refLit = job.lit;
        System.arraycopy(job.out, 0, ref, 0, ref.length);
        long t1b = System.nanoTime(); // the copy counts for neither
        boolean done = floodMerged(job, s);
        if (done) {
            finish(job, s, false);
        }
        long t2 = System.nanoTime();
        if (!done) {
            CHECK_OVERFLOW.incrementAndGet();
        } else {
            int differ = 0;
            int worst = 0;
            if (job.lit != refLit) {
                differ = ref.length;
                worst = 255;
            } else if (refLit) {
                for (int i = 0; i < ref.length; i++) {
                    int d = Math.abs((ref[i] & 255) - (job.out[i] & 255));
                    if (d != 0) {
                        differ++;
                        worst = Math.max(worst, d);
                    }
                }
            }
            final int w = worst;
            CHECK_DIFFER.addAndGet(differ);
            CHECK_WORST.accumulateAndGet(w, Math::max);
            CHECK_EACH_NS.addAndGet(t1 - t0);
            CHECK_MERGED_NS.addAndGet(t2 - t1b);
            long n = CHECKED.incrementAndGet();
            if (n % 50 == 0) {
                Lumis.LOGGER.info("Light color check: {} sections merged of {} with 2+ lights; {} checked, {} bytes "
                        + "differ (worst {}), {} overflows; per light {} ms, merged {} ms per section",
                        MERGED_JOBS.get(), MULTI_JOBS.get(), n, CHECK_DIFFER.get(), CHECK_WORST.get(),
                        CHECK_OVERFLOW.get(), String.format(java.util.Locale.ROOT, "%.3f", CHECK_EACH_NS.get() / 1e6 / n),
                        String.format(java.util.Locale.ROOT, "%.3f", CHECK_MERGED_NS.get() / 1e6 / n));
            }
        }
        System.arraycopy(ref, 0, job.out, 0, ref.length);
        job.lit = refLit;
        job.dark = dark && refLit;
    }

    /** Writes the section's texels from the sums. */
    private static void finish(Job job, Scratch s, boolean anyDark) {
        byte[] actual = s.actual;
        byte[] out = job.out;
        boolean lit = false;
        if (anyDark) {
            if (job.outDim == null) {
                job.outDim = new byte[4096];
            }
            Arrays.fill(job.outDim, (byte) 0);
        }
        for (int z = 0; z < 16; z++) {
            for (int y = 0; y < 16; y++) {
                for (int x = 0; x < 16; x++) {
                    int t = (z << 4 | y) << 4 | x;
                    float w = s.sumW[t];
                    int a = actual[((y + 17) * R + z + 17) * R + x + 17];
                    if (w <= 0f || a == 0) {
                        continue;
                    }
                    if (!lit) {
                        // Pooled buffer: clear it once, the loop only writes lit texels.
                        Arrays.fill(out, (byte) 0);
                        lit = true;
                    }
                    float co = s.sumCo[t] / w;
                    float cg = s.sumCg[t] / w;
                    int p = t * 4;
                    out[p] = (byte) Math.round(Math.max(0f, Math.min(1f, co * 0.25f + 0.5f)) * 255f);
                    out[p + 1] = (byte) Math.round(Math.max(0f, Math.min(1f, cg * 0.25f + 0.5f)) * 255f);
                    out[p + 2] = (byte) 255;
                    // Alpha: the static block light level (/15), so dynamic lights can be weighed against it.
                    out[p + 3] = (byte) (a * 17);
                    if (anyDark) {
                        job.outDim[t] = (byte) Math.round(Math.min(1f, s.sumDark[t] / w) * 255f);
                    }
                }
            }
        }
        job.lit = lit;
        job.dark = anyDark && lit;
    }

    /**
     * Allocates the bound 3D texture ({@code sizeXZ × sizeY × sizeXZ}) filled with zeros (0.13.2). On GL 4.4+ the driver
     * clears it; otherwise one zero buffer of 16 depth layers is uploaded slab by slab. Before, a zeroed buffer of the
     * whole volume was allocated each time (32 MB of native memory for the colour volume on HIGH). Inside an upload
     * batch (tight unpacking, no unpack buffer bound).
     */
    private static void allocateZeroed3D(int tex, int internalFormat, int format, int bytesPerTexel) {
        allocateZeroed3D(tex, internalFormat, format, bytesPerTexel, sizeXZ, sizeY);
    }

    /** As above for any {@code xz × y × xz} volume (0.14.0, TA-13.3: the far volume too); xz a multiple of 16. */
    static void allocateZeroed3D(int tex, int internalFormat, int format, int bytesPerTexel, int xz, int y) {
        GlCalls.texImage3D(GL12C.GL_TEXTURE_3D, 0, internalFormat, xz, y, xz, 0, format,
                GL11C.GL_UNSIGNED_BYTE, (ByteBuffer) null);
        if (com.solarbiscuit.atmosphera.lib.gpu.GlCaps.atLeast(4, 4)) {
            org.lwjgl.opengl.GL44C.glClearTexImage(tex, 0, format, GL11C.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            return;
        }
        ByteBuffer zeros = NativeMemory.calloc(xz * y * 16 * bytesPerTexel);
        try {
            for (int z = 0; z < xz; z += 16) {
                GlCalls.texSubImage3D(GL12C.GL_TEXTURE_3D, 0, 0, 0, z, xz, y, 16, format, GL11C.GL_UNSIGNED_BYTE, zeros);
            }
        } finally {
            NativeMemory.free(zeros);
        }
    }

    /** The darkness volume (0.8.1): same size and wrapping as the colour volume, one byte per block, zeros. */
    private static void allocateDim() {
        dimTexture = GpuResources.texture("Lumis light darkness");
        int previousUnit = GL11C.glGetInteger(GL13C.GL_ACTIVE_TEXTURE);
        GL13C.glActiveTexture(GL13C.GL_TEXTURE15);
        int previous = GL11C.glGetInteger(GL12C.GL_TEXTURE_BINDING_3D);
        GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, dimTexture);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MIN_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_MAG_FILTER, GL11C.GL_LINEAR);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_WRAP_S, GL11C.GL_REPEAT);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL11C.GL_TEXTURE_WRAP_T, GL11C.GL_REPEAT);
        GL11C.glTexParameteri(GL12C.GL_TEXTURE_3D, GL12C.GL_TEXTURE_WRAP_R, GL11C.GL_REPEAT);
        // The caller (drainDone) has its upload batch open: tight unpacking is already set.
        allocateZeroed3D(dimTexture, GL30C.GL_R8, GL11C.GL_RED, 1);
        GlCalls.bindTexture(GL12C.GL_TEXTURE_3D, previous);
        GL13C.glActiveTexture(previousUnit);
        GpuResources.textureBytes(dimTexture, (long) sizeXZ * sizeY * sizeXZ);
        if (uploadDim == null) {
            uploadDim = NativeMemory.alloc(4096);
        }
        logOnce("dark light found: darkness volume on (" + (sizeXZ * sizeY * sizeXZ >> 20) + " MB)");
    }

    private static void uploadDimSlot(int slot, byte[] r) {
        int x = slot % nxz;
        int z = (slot / nxz) % nxz;
        int y = slot / (nxz * nxz);
        uploadDim.clear();
        if (r == null) {
            MemoryUtil.memSet(uploadDim, 0);
        } else {
            uploadDim.put(r).flip();
        }
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.texSubImage3D(15, dimTexture, x * 16, y * 16, z * 16, 16, 16, 16,
                GL11C.GL_RED, GL11C.GL_UNSIGNED_BYTE, uploadDim);
    }

    private static void uploadSlot(int slot, byte[] rgba) {
        int x = slot % nxz;
        int z = (slot / nxz) % nxz;
        int y = slot / (nxz * nxz);
        upload.clear();
        if (rgba == null) {
            MemoryUtil.memSet(upload, 0);
        } else {
            upload.put(rgba).flip();
        }
        // Texel layout: x fastest, then y, then z (rows, then images). Direct state access where available (0.6.8).
        com.solarbiscuit.atmosphera.lib.gpu.AtmosGl.texSubImage3D(15, texture, x * 16, y * 16, z * 16, 16, 16, 16,
                GL11C.GL_RGBA, GL11C.GL_UNSIGNED_BYTE, upload);
    }

    /**
     * The light colour at a world position, trilinear like the shader: {@code out = (Co, Cg, coverage, static block
     * level 0..15)}. Returns false (and coverage 0) outside the window or where nothing is coloured. Render thread.
     */
    static boolean sample(double x, double y, double z, float[] out) {
        out[0] = out[1] = out[2] = out[3] = 0f;
        if (cpu == null || centreX == Integer.MIN_VALUE) {
            return false;
        }
        double fx = x - 0.5;
        double fy = y - 0.5;
        double fz = z - 0.5;
        int x0 = (int) Math.floor(fx);
        int y0 = (int) Math.floor(fy);
        int z0 = (int) Math.floor(fz);
        float tx = (float) (fx - x0);
        float ty = (float) (fy - y0);
        float tz = (float) (fz - z0);
        float r = 0f;
        float g = 0f;
        float b = 0f;
        float a = 0f;
        float dim = 0f;
        sampledDim = 0f;
        // 0.14.4: seven samples in eight have all their corners in one section, found once.
        int lx = x0 & 15;
        int ly = y0 & 15;
        int lz = z0 & 15;
        if (lx < 15 && ly < 15 && lz < 15) {
            int sx = x0 >> 4;
            int sy = y0 >> 4;
            int sz = z0 >> 4;
            if (!inWindow(sx, sy, sz)) {
                return false;
            }
            int slot = slot(sx, sy, sz);
            byte[] data = cpu[slot];
            if (data == null || uploadedOwner[slot] != SectionPos.asLong(sx, sy, sz)) {
                return false;
            }
            byte[] dark = cpuDim[slot];
            for (int c = 0; c < 8; c++) {
                float w = ((c & 1) != 0 ? tx : 1f - tx) * ((c & 2) != 0 ? ty : 1f - ty) * ((c & 4) != 0 ? tz : 1f - tz);
                if (w <= 0f) {
                    continue;
                }
                int t = (((lz + (c >> 2 & 1)) << 4 | (ly + (c >> 1 & 1))) << 4 | (lx + (c & 1))) * 4;
                r += w * (data[t] & 0xFF);
                g += w * (data[t + 1] & 0xFF);
                b += w * (data[t + 2] & 0xFF);
                a += w * (data[t + 3] & 0xFF);
                if (dark != null) {
                    dim += w * (dark[t >> 2] & 0xFF);
                }
            }
            return finishSample(r, g, b, a, dim, out);
        }
        for (int c = 0; c < 8; c++) {
            int cx = x0 + (c & 1);
            int cy = y0 + (c >> 1 & 1);
            int cz = z0 + (c >> 2 & 1);
            float w = ((c & 1) != 0 ? tx : 1f - tx) * ((c & 2) != 0 ? ty : 1f - ty) * ((c & 4) != 0 ? tz : 1f - tz);
            if (w <= 0f) {
                continue;
            }
            int sx = cx >> 4;
            int sy = cy >> 4;
            int sz = cz >> 4;
            if (!inWindow(sx, sy, sz)) {
                continue;
            }
            int slot = slot(sx, sy, sz);
            byte[] data = cpu[slot];
            if (data == null || uploadedOwner[slot] != SectionPos.asLong(sx, sy, sz)) {
                continue;
            }
            int t = (((cz & 15) << 4 | (cy & 15)) << 4 | (cx & 15)) * 4;
            r += w * (data[t] & 0xFF);
            g += w * (data[t + 1] & 0xFF);
            b += w * (data[t + 2] & 0xFF);
            a += w * (data[t + 3] & 0xFF);
            byte[] dark = cpuDim[slot];
            if (dark != null) {
                dim += w * (dark[t >> 2] & 0xFF);
            }
        }
        return finishSample(r, g, b, a, dim, out);
    }

    /** The weighted sums of {@link #sample} as its result. */
    private static boolean finishSample(float r, float g, float b, float a, float dim, float[] out) {
        if (b < 0.02f * 255f) {
            return false;
        }
        out[0] = (r / b - 0.5f) * 4f;
        out[1] = (g / b - 0.5f) * 4f;
        out[2] = b / 255f;
        out[3] = a / b * 15f;
        sampledDim = Math.min(1f, dim / b);
        return true;
    }

    /** Worker statistics: sections computed with emitters, and their total time. */
    static final AtomicLong JOBS = new AtomicLong();
    static final AtomicLong JOB_NS = new AtomicLong();
    /** LR-12: sections with two or more lights, and those of them computed with one merged flood. */
    static final AtomicLong MULTI_JOBS = new AtomicLong();
    static final AtomicLong MERGED_JOBS = new AtomicLong();
    private static final boolean CHECK = Boolean.parseBoolean(
            com.solarbiscuit.atmosphera.lib.client.DevFlags.text("hue_check", "false"));
    private static final AtomicLong CHECKED = new AtomicLong();
    private static final AtomicLong CHECK_DIFFER = new AtomicLong();
    private static final java.util.concurrent.atomic.AtomicInteger CHECK_WORST = new java.util.concurrent.atomic.AtomicInteger();
    private static final AtomicLong CHECK_OVERFLOW = new AtomicLong();
    private static final AtomicLong CHECK_EACH_NS = new AtomicLong();
    private static final AtomicLong CHECK_MERGED_NS = new AtomicLong();

    static String describe() {
        long n = JOBS.get();
        String work = n == 0 ? "no sections computed yet" : n + " sections computed, " + String.format(java.util.Locale.ROOT,
                "%.2f", JOB_NS.get() / 1e6 / n) + " ms each";
        return texture == 0 ? "off" : sizeXZ + "x" + sizeY + "x" + sizeXZ + " (" + (sizeXZ * sizeY * sizeXZ * 4 >> 20)
                + " MB), " + EmitterIndex.size() + " sections with emitters, " + DIRTY.size() + " queued, " + work
                + ", " + jobsCreated + " pooled jobs, " + MERGED_JOBS.get() + " of " + MULTI_JOBS.get()
                + " sections with 2+ lights in one flood";
    }

    static void logOnce(String what) {
        Lumis.LOGGER.info("Light colour: {}", what);
    }
}
