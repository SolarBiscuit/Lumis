package com.solarbiscuit.atmosphera.lumis.util;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * A queue that keeps only the latest value per key (0.13.2): NeoVoxy's mesh threads report LOD sections, the render
 * thread takes them within a budget. A section reported again before it was taken replaces its earlier report instead
 * of queueing a second copy, so the backlog of a full LOD rebuild is bounded by the number of sections, not by the
 * number of reports (it buffered tens of MB before). Keys come out in the order they were first queued.
 * <p>
 * Any number of producer threads; one consumer.
 */
public final class LatestQueue<T> {
    private final ConcurrentHashMap<Long, T> latest = new ConcurrentHashMap<>();
    private final ConcurrentLinkedQueue<Long> order = new ConcurrentLinkedQueue<>();

    /** Queues a value, replacing one still waiting under the same key. Any thread. */
    public void offer(long key, T value) {
        Long boxed = key;
        if (latest.put(boxed, value) == null) {
            order.add(boxed);
        }
    }

    /** The next waiting value, or null. Consumer thread. */
    public T poll() {
        Long key;
        while ((key = order.poll()) != null) {
            T value = latest.remove(key);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    /** Values waiting (an estimate while producers run). */
    public int size() {
        return latest.size();
    }

    /**
     * Drops everything waiting. The order first: a value left without a key would block its key for good (a later
     * offer would replace it and never queue the key again); a key left without a value is skipped by {@link #poll}.
     */
    public void clear() {
        order.clear();
        latest.clear();
    }
}
