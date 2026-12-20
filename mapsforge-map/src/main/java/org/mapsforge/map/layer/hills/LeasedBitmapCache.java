/*
 * Copyright 2026 jhotadhari
 *
 * This program is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Lesser General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License along with
 * this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.mapsforge.map.layer.hills;

import org.mapsforge.core.graphics.HillshadingBitmap;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Byte-capped LRU cache of hill shading bitmaps with reference counted leases, used by {@link HgtCache}
 * when eager recycling of evicted bitmaps is enabled.
 * <p>
 * Safety model:
 * <ul>
 * <li>Every reader obtains a {@link HillshadingBitmapLease} via {@link #acquire} and closes it once it no longer
 * reads the bitmap.</li>
 * <li>An entry is only evicted while its lease count is zero, and eviction happens under the same lock that
 * {@link #acquire} uses to look up entries and increment the count. An evicted entry is removed from the map first,
 * so no lease can be obtained on it afterwards. Hence a bitmap is disposed only when no reader can still use it,
 * and exactly once.</li>
 * <li>Leased entries are skipped by eviction and trimmed when their last lease is closed, so the byte limit can be
 * exceeded temporarily by the bitmaps actually in use.</li>
 * <li>Entries handed out via {@link #acquireUnmanaged} (callers that cannot release) are never disposed. They are
 * evicted like any other entry, i.e. only dropped from the cache, leaving the bitmap to the garbage collector.</li>
 * <li>Futures are awaited and bitmaps disposed outside the lock.</li>
 * <li>An entry whose calculation failed is dropped once unused, so the next request calculates it again.</li>
 * </ul>
 * The size of an entry is booked once its bitmap is calculated, using the real size.
 *
 * @param <K> key type
 */
final class LeasedBitmapCache<K> {

    private static final Logger LOGGER = Logger.getLogger(LeasedBitmapCache.class.getName());

    interface Disposer {
        void dispose(HillshadingBitmap bitmap);
    }

    interface FutureFactory<K> {
        Future<HillshadingBitmap> create(K key);
    }

    private static final class Entry<K> {
        final K key;
        final Future<HillshadingBitmap> future;
        int refs = 0;
        boolean sized = false;
        boolean removed = false;
        boolean disposed = false;
        boolean neverDispose = false;
        boolean failed = false;
        long accountedBytes = 0;
        HillshadingBitmap bitmap = null;

        Entry(K key, Future<HillshadingBitmap> future) {
            this.key = key;
            this.future = future;
        }
    }

    private final Object lock = new Object();
    // Access-ordered: iteration order is least recently acquired first.
    private final LinkedHashMap<K, Entry<K>> map = new LinkedHashMap<>(16, 0.75f, true);
    private final int minCount;
    private final int maxCount;
    private final long maxBytes;
    private final Disposer disposer;
    private long totalBytes = 0;
    private boolean closed = false;

    LeasedBitmapCache(int minCount, int maxCount, long maxBytes, Disposer disposer) {
        this.minCount = minCount;
        this.maxCount = maxCount;
        this.maxBytes = maxBytes;
        this.disposer = disposer;
    }

    /**
     * Blocks while the bitmap is being calculated.
     *
     * @return a lease on the (possibly freshly calculated) bitmap, or null if there is no bitmap for this key.
     */
    HillshadingBitmapLease acquire(K key, FutureFactory<K> factory, long estimateBytes) throws InterruptedException, ExecutionException {
        final Entry<K> entry = acquireEntry(key, factory, estimateBytes);
        if (entry.bitmap == null) {
            release(entry);
            return null;
        }
        return new HillshadingBitmapLease(entry.bitmap, new Runnable() {
            @Override
            public void run() {
                release(entry);
            }
        });
    }

    /**
     * For callers that cannot release: the entry is marked to be never disposed.
     * Blocks while the bitmap is being calculated.
     *
     * @return the (possibly freshly calculated) bitmap, or null if there is no bitmap for this key.
     */
    HillshadingBitmap acquireUnmanaged(K key, FutureFactory<K> factory, long estimateBytes) throws InterruptedException, ExecutionException {
        final Entry<K> entry = acquireEntry(key, factory, estimateBytes);
        synchronized (this.lock) {
            entry.neverDispose = true;
        }
        release(entry);
        return entry.bitmap;
    }

    /**
     * Evicts all entries that are not currently leased. Leased entries stay.
     */
    void clear() {
        final List<HillshadingBitmap> toDispose = new ArrayList<>();
        synchronized (this.lock) {
            evictWhile(toDispose, true);
        }
        disposeAll(toDispose);
    }

    /**
     * Like {@link #clear()}, and from now on entries are dropped as soon as their last lease is closed.
     */
    void close() {
        final List<HillshadingBitmap> toDispose = new ArrayList<>();
        synchronized (this.lock) {
            this.closed = true;
            evictWhile(toDispose, true);
        }
        disposeAll(toDispose);
    }

    long getTotalBytes() {
        synchronized (this.lock) {
            return this.totalBytes;
        }
    }

    int getEntryCount() {
        synchronized (this.lock) {
            return this.map.size();
        }
    }

    /**
     * @return the entry with one reference taken; its bitmap is set (possibly null). The caller must release it.
     */
    private Entry<K> acquireEntry(K key, FutureFactory<K> factory, long estimateBytes) throws InterruptedException, ExecutionException {
        final Entry<K> entry;
        synchronized (this.lock) {
            Entry<K> existing = this.map.get(key);
            if (existing == null) {
                existing = new Entry<>(key, factory.create(key));
                this.map.put(key, existing);
            }
            existing.refs++;
            entry = existing;
        }

        boolean success = false;
        try {
            if (!entry.future.isDone()) {
                // Make room for the upcoming bitmap, the limit otherwise only counts calculated entries
                disposeAll(evictFor(estimateBytes));
            }

            final HillshadingBitmap bitmap;
            try {
                bitmap = entry.future.get();
            } catch (ExecutionException | CancellationException e) {
                // The future keeps its failure, so drop the entry once unused and calculate again on the next request.
                // (An InterruptedException only means this caller stopped waiting, the calculation may still succeed.)
                synchronized (this.lock) {
                    entry.failed = true;
                }
                throw e;
            }

            // Note: if this caller computed the bitmap and is interrupted before the bitmap is recorded below, the
            // bitmap is never disposed, only left to the garbage collector.
            final List<HillshadingBitmap> toDispose;
            synchronized (this.lock) {
                if (bitmap != null) {
                    entry.bitmap = bitmap;
                    if (!entry.sized && !entry.removed) {
                        entry.accountedBytes = Math.max(0, bitmap.getSizeBytes());
                        this.totalBytes += entry.accountedBytes;
                    }
                }
                entry.sized = true;
                toDispose = trim();
            }
            disposeAll(toDispose);

            success = true;
            return entry;
        } finally {
            if (!success) {
                release(entry);
            }
        }
    }

    private void release(Entry<K> entry) {
        final List<HillshadingBitmap> toDispose;
        synchronized (this.lock) {
            entry.refs--;
            if (entry.failed && entry.refs == 0 && !entry.removed && this.map.get(entry.key) == entry) {
                // A failed entry has neither a bitmap nor a booked size
                this.map.remove(entry.key);
                entry.removed = true;
            }
            toDispose = trim();
        }
        disposeAll(toDispose);
    }

    // ---- lock must be held below ----

    private boolean isOverLimit() {
        return this.closed || this.map.size() > this.maxCount || (this.map.size() > this.minCount && this.totalBytes > this.maxBytes);
    }

    private List<HillshadingBitmap> trim() {
        final List<HillshadingBitmap> out = new ArrayList<>();
        evictWhile(out, false);
        return out;
    }

    private void evictWhile(List<HillshadingBitmap> out, boolean all) {
        final Iterator<Entry<K>> iterator = this.map.values().iterator();
        while (iterator.hasNext() && (all || isOverLimit())) {
            final Entry<K> entry = iterator.next();
            if (entry.refs > 0) {
                continue;
            }
            iterator.remove();
            markRemoved(entry, out);
        }
    }

    private void markRemoved(Entry<K> entry, List<HillshadingBitmap> out) {
        entry.removed = true;
        this.totalBytes -= entry.accountedBytes;
        entry.accountedBytes = 0;
        if (entry.bitmap != null && !entry.disposed && !entry.neverDispose) {
            entry.disposed = true;
            out.add(entry.bitmap);
        }
    }

    // ---- lock must not be held below ----

    private List<HillshadingBitmap> evictFor(long bytes) {
        final List<HillshadingBitmap> out = new ArrayList<>();
        synchronized (this.lock) {
            final Iterator<Entry<K>> iterator = this.map.values().iterator();
            while (iterator.hasNext() && bytes + this.totalBytes > this.maxBytes) {
                final Entry<K> entry = iterator.next();
                if (entry.refs > 0) {
                    continue;
                }
                iterator.remove();
                markRemoved(entry, out);
            }
        }
        return out;
    }

    private void disposeAll(List<HillshadingBitmap> bitmaps) {
        for (HillshadingBitmap bitmap : bitmaps) {
            try {
                this.disposer.dispose(bitmap);
            } catch (RuntimeException e) {
                LOGGER.log(Level.WARNING, "Failed to dispose hill shading bitmap", e);
            }
        }
    }
}
