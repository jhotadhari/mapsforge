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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A lease on a hill shading bitmap handed out by a {@link ShadeTileSource}.
 * <p>
 * The bitmap may be read (drawn, or merged into a neighbor) until the lease is closed.
 * After {@link #close()} the bitmap must not be used any more: an {@link HgtCache} with
 * eager recycling enabled may recycle it as soon as its last lease is closed.
 * <p>
 * Closing a lease more than once has no effect.
 */
public final class HillshadingBitmapLease implements AutoCloseable {

    private final HillshadingBitmap bitmap;
    private final Runnable release;
    private final AtomicBoolean closed = new AtomicBoolean(false);

    /**
     * @param bitmap  the leased bitmap, not null.
     * @param release called once when the lease is closed, may be null.
     */
    public HillshadingBitmapLease(HillshadingBitmap bitmap, Runnable release) {
        if (bitmap == null) {
            throw new IllegalArgumentException("bitmap must not be null");
        }
        this.bitmap = bitmap;
        this.release = release;
    }

    /**
     * Wraps a bitmap whose lifetime is not managed by the source (closing the lease does nothing).
     *
     * @param bitmap the bitmap, may be null.
     * @return a lease on the bitmap, or null if the bitmap is null.
     */
    public static HillshadingBitmapLease unmanaged(HillshadingBitmap bitmap) {
        return bitmap == null ? null : new HillshadingBitmapLease(bitmap, null);
    }

    /**
     * @return the leased bitmap. Must not be used after {@link #close()}.
     */
    public HillshadingBitmap getBitmap() {
        return this.bitmap;
    }

    /**
     * @return whether {@link #close()} has been called.
     */
    public boolean isClosed() {
        return this.closed.get();
    }

    @Override
    public void close() {
        if (this.closed.compareAndSet(false, true) && this.release != null) {
            this.release.run();
        }
    }
}
