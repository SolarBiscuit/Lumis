package com.solarbiscuit.atmosphera.lumis.color;

/**
 * 0.20.0: the light emitters of one distant (LOD) section, and what they add to the 16-block cells of {@link FarHue}.
 * <p>
 * A cell's color is a sum over the emitters that reach it, so a section's share is worked out once and kept. Until 0.19 every report
 * made {@code FarHue} go through all emitters of a 256-block brick again: with lava or glowing plants, thousands of times
 * the same work while distant terrain loads (90% of Lumis's CPU samples in RatPack 2.9).
 * Immutable, except the kept share, which only the {@code lumis-far} worker makes and reads.
 */
public final class FarCells {
    public static final int CELL = 16;
    /** Cells per side of a brick. */
    public static final int BRICK = 16;
    /** A light reaches 15 blocks at most. */
    private static final int REACH = 15;
    /** Fewer emitters than this are gone through each time: their cells would take more memory than they do. */
    private static final int FEW = 32;

    public final int minX;
    public final int minY;
    public final int minZ;
    public final int maxX;
    public final int maxY;
    public final int maxZ;
    private final int count;
    private final long hash;

    /** {x, y, z, level << 16 | chroma} each, in world space; null once {@link #cells} has taken their place. */
    private int[] emitters;
    /** The share: a cell's place, 10 bits an axis from {@link #baseX}, and its {weight, Co, Cg, brightest}. */
    private int[] cells;
    private float[] shares;
    private int baseX;
    private int baseY;
    private int baseZ;

    /** Any thread. The array is kept. */
    public FarCells(int[] emitters) {
        this.emitters = emitters;
        this.count = emitters.length / 4;
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, z0 = Integer.MAX_VALUE;
        int x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE, z1 = Integer.MIN_VALUE;
        long h = count;
        for (int i = 0; i < emitters.length; i += 4) {
            int x = emitters[i], y = emitters[i + 1], z = emitters[i + 2];
            x0 = Math.min(x0, x);
            x1 = Math.max(x1, x);
            y0 = Math.min(y0, y);
            y1 = Math.max(y1, y);
            z0 = Math.min(z0, z);
            z1 = Math.max(z1, z);
            h = (h ^ ((long) x << 32 | z & 0xFFFFFFFFL)) * 0x9E3779B97F4A7C15L;
            h = (h ^ h >>> 32 ^ ((long) y << 32 | emitters[i + 3] & 0xFFFFFFFFL)) * 0xC2B2AE3D27D4EB4FL;
            h ^= h >>> 29;
        }
        minX = x0;
        minY = y0;
        minZ = z0;
        maxX = x1;
        maxY = y1;
        maxZ = z1;
        hash = h;
    }

    public boolean isEmpty() {
        return count == 0;
    }

    /** Whether both hold the same emitters: a section meshed again for another reason changes no color. */
    public boolean same(FarCells other) {
        return other != null && count == other.count && hash == other.hash && minX == other.minX && maxX == other.maxX
                && minY == other.minY && maxY == other.maxY && minZ == other.minZ && maxZ == other.maxZ;
    }

    /** The sums of one brick's cells, x fastest, then y, then z. One thread at a time. */
    public static final class Sums {
        private final float[] sum = new float[BRICK * BRICK * BRICK * 4];
        private float[] scratch = new float[0];
        private boolean any;

        public void clear() {
            java.util.Arrays.fill(sum, 0f);
            any = false;
        }

        /** Whether any light reached the brick. */
        public boolean any() {
            return any;
        }

        /** RGBA8 per cell: Co and Cg as {@code c * 0.25 + 0.5}, whether there is a color, and the light level over 15. */
        public void write(byte[] out) {
            for (int p = 0; p < sum.length; p += 4) {
                float w = sum[p];
                if (w <= 0f) {
                    out[p] = out[p + 1] = out[p + 2] = out[p + 3] = 0;
                    continue;
                }
                out[p] = (byte) Math.round(Math.max(0f, Math.min(1f, sum[p + 1] / w * 0.25f + 0.5f)) * 255f);
                out[p + 1] = (byte) Math.round(Math.max(0f, Math.min(1f, sum[p + 2] / w * 0.25f + 0.5f)) * 255f);
                out[p + 2] = (byte) 255;
                out[p + 3] = (byte) Math.round(Math.min(1f, sum[p + 3] / 15f) * 255f);
            }
        }
    }

    /** Adds this section's light to the brick whose lowest corner is at these blocks. The worker thread only. */
    public void addTo(Sums to, int ox, int oy, int oz) {
        if (count > FEW && cells == null) {
            gather(to);
        }
        int bx = ox >> 4, by = oy >> 4, bz = oz >> 4;
        if (cells == null || cells.length == 0) {
            if (emitters != null) {
                splat(emitters, to.sum, bx, by, bz, BRICK, BRICK, BRICK, to);
            }
            return;
        }
        int dx = baseX - bx, dy = baseY - by, dz = baseZ - bz;
        float[] sum = to.sum;
        for (int i = 0, s = 0; i < cells.length; i++, s += 4) {
            int c = cells[i];
            int x = (c & 1023) + dx, y = (c >> 10 & 1023) + dy, z = (c >> 20 & 1023) + dz;
            if (((x | y | z) & -BRICK) != 0) {
                continue; // outside 0-15 on an axis
            }
            int p = ((z * BRICK + y) * BRICK + x) * 4;
            sum[p] += shares[s];
            sum[p + 1] += shares[s + 1];
            sum[p + 2] += shares[s + 2];
            sum[p + 3] = Math.max(sum[p + 3], shares[s + 3]);
            to.any = true;
        }
    }

    /** Works the share out; keeps the emitters instead (and an empty list of cells) where they are the shorter list. */
    private void gather(Sums tmp) {
        baseX = minX - REACH >> 4;
        baseY = minY - REACH >> 4;
        baseZ = minZ - REACH >> 4;
        int nx = (maxX + REACH >> 4) - baseX + 1, ny = (maxY + REACH >> 4) - baseY + 1, nz = (maxZ + REACH >> 4) - baseZ + 1;
        if (nx > 1024 || ny > 1024 || nz > 1024 || (long) nx * ny * nz > 1 << 20) {
            cells = new int[0]; // no LOD section is this large
            return;
        }
        int size = nx * ny * nz;
        if (tmp.scratch.length < size * 4) {
            tmp.scratch = new float[size * 4];
        } else {
            java.util.Arrays.fill(tmp.scratch, 0, size * 4, 0f);
        }
        float[] all = tmp.scratch;
        splat(emitters, all, baseX, baseY, baseZ, nx, ny, nz, null);
        int n = 0;
        for (int p = 0; p < size * 4; p += 4) {
            if (all[p] > 0f) {
                n++;
            }
        }
        if (n > count) {
            cells = new int[0];
            return;
        }
        int[] at = new int[n];
        float[] kept = new float[n * 4];
        n = 0;
        for (int i = 0; i < size; i++) {
            if (all[i * 4] > 0f) {
                at[n] = i % nx | i / nx % ny << 10 | i / (nx * ny) << 20;
                System.arraycopy(all, i * 4, kept, n * 4, 4);
                n++;
            }
        }
        shares = kept;
        cells = at;
        emitters = null;
    }

    /** Each emitter's light in the cells it reaches ({@code level - distance to the cell's nearest point}) of a box of cells. */
    private static void splat(int[] e, float[] sum, int bx, int by, int bz, int nx, int ny, int nz, Sums mark) {
        for (int i = 0; i < e.length; i += 4) {
            int word = e[i + 3];
            int level = word >>> 16 & 15;
            // Dark light (0.8.1) reads as neutral far away (the far volume keeps no darkness).
            float co = EmitterColors.co(word), cg = EmitterColors.cg(word);
            int ex = e[i] - (bx << 4), ey = e[i + 1] - (by << 4), ez = e[i + 2] - (bz << 4);
            int x0 = Math.max(0, ex - level >> 4), x1 = Math.min(nx - 1, ex + level >> 4);
            int y0 = Math.max(0, ey - level >> 4), y1 = Math.min(ny - 1, ey + level >> 4);
            int z0 = Math.max(0, ez - level >> 4), z1 = Math.min(nz - 1, ez + level >> 4);
            int reach = level * level;
            for (int z = z0; z <= z1; z++) {
                int dz = Math.max(0, Math.max((z << 4) - ez, ez - (z << 4) - CELL));
                for (int y = y0; y <= y1; y++) {
                    int dy = Math.max(0, Math.max((y << 4) - ey, ey - (y << 4) - CELL));
                    int dyz = dy * dy + dz * dz;
                    if (dyz >= reach) {
                        continue;
                    }
                    int p = ((z * ny + y) * nx + x0) * 4;
                    for (int x = x0; x <= x1; x++, p += 4) {
                        int dx = Math.max(0, Math.max((x << 4) - ex, ex - (x << 4) - CELL));
                        int d2 = dx * dx + dyz;
                        if (d2 >= reach) {
                            continue;
                        }
                        float light = d2 == 0 ? level : level - (float) Math.sqrt(d2);
                        sum[p] += light;
                        sum[p + 1] += light * co;
                        sum[p + 2] += light * cg;
                        sum[p + 3] = Math.max(sum[p + 3], light);
                        if (mark != null) {
                            mark.any = true;
                        }
                    }
                }
            }
        }
    }
}
