/*
 * Copyright 2017-2022 usrusr
 * Copyright 2024 Sublimis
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

import java.util.concurrent.ExecutionException;

/**
 * {@link MemoryCachingHgtReaderTileSource} or a wrapper thereof
 */
public interface ShadeTileSource {

    /**
     * prepare anything lazily derived from configuration off this thread
     */
    void prepareOnThread();

    /**
     * main work method
     */
    HillshadingBitmap getHillshadingBitmap(int latitudeOfSouthWestCorner, int longituedOfSouthWestCorner, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws ExecutionException, InterruptedException;

    /**
     * Like {@link #getHillshadingBitmap}, but returns a lease that must be closed when the bitmap is no longer used.
     * This allows sources to recycle bitmaps that are no longer in use.
     * <p>
     * The default implementation wraps {@link #getHillshadingBitmap} in an unmanaged lease (closing it does nothing).
     *
     * @return A lease on the bitmap, or null if there is no data.
     */
    default HillshadingBitmapLease acquireHillshadingBitmap(int latitudeOfSouthWestCorner, int longitudeOfSouthWestCorner, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws ExecutionException, InterruptedException {
        return HillshadingBitmapLease.unmanaged(getHillshadingBitmap(latitudeOfSouthWestCorner, longitudeOfSouthWestCorner, zoomLevel, pxPerLat, pxPerLon, color));
    }

    /**
     * Release cached bitmaps that are not in use. The default implementation does nothing.
     */
    default void clearMemory() {
    }

    /**
     * @return Whether this source may recycle bitmaps once their leases are closed, i.e. whether readers must use
     * {@link #acquireHillshadingBitmap} and must not use a bitmap after closing its lease. The default is {@code false}.
     */
    default boolean isRecycleEvictedBitmaps() {
        return false;
    }

    void applyConfiguration(boolean allowParallel);

    ShadingAlgorithm getAlgorithm();

    void setAlgorithm(ShadingAlgorithm algorithm);

    /**
     * @return Whether the zoom level is supported on the lat/lon coordinates.
     */
    boolean isZoomLevelSupported(int zoomLevel, int lat, int lon);

    void interruptAndDestroy();
}
