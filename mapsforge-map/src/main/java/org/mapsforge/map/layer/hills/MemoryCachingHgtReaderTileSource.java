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

import org.mapsforge.core.graphics.GraphicFactory;
import org.mapsforge.core.graphics.HillshadingBitmap;
import org.mapsforge.core.util.Constants;

import java.util.concurrent.ExecutionException;

/**
 * Mutable configuration frontend for an underlying {@link HgtCache} (that will be replaced in one piece when parameters change)
 */
public class MemoryCachingHgtReaderTileSource implements ShadeTileSource {
    /**
     * No need for this to ever be greater than 1, as bitmap filtering uses at most a bicubic interpolation.
     */
    public static final int PaddingSizeDefault = 1;

    // To prevent cache starvation
    protected final int CacheMinCount = 1;

    // Each HGT file contains 1° x 1° DEM data, so there can be at most 180 x 360 HGT files.
    // The actual number of files is smaller because there is currently no bathymetric data.
    protected final int CacheMaxCount = 360 * 180;

    // One 1" HGT file converted to a same-sized bitmap is about 13 MB, for high-quality this is 52 MB.
    // For ultra-low-quality while rendering wide zoom in adaptive mode, bitmap size per 1" HGT file can be as low as a few hundred bytes.
    protected final long CacheMaxBytes = Constants.MAX_MEMORY_MB * 1000 * 1000 / 10;

    private final GraphicFactory graphicsFactory;
    private HgtCache currentCache;
    private DemFolder demFolder;
    private ShadingAlgorithm algorithm;
    private volatile long cacheMaxBytes = CacheMaxBytes;
    private volatile boolean recycleEvictedBitmaps = false;

    /**
     * 2024-10: This no longer affects performance as much as before, so it simply should be set to {@code true}.
     * Performance is not a big issue any more because no excess shading tiles are loaded beyond the required tiles used for display.
     */
    protected final boolean isEnableInterpolationOverlap;
    protected final int padding;

    public MemoryCachingHgtReaderTileSource(DemFolder demFolder, ShadingAlgorithm algorithm, GraphicFactory graphicsFactory, boolean isEnableInterpolationOverlap) {
        this.graphicsFactory = graphicsFactory;
        this.demFolder = demFolder;
        this.algorithm = algorithm;
        this.isEnableInterpolationOverlap = isEnableInterpolationOverlap;
        this.padding = this.isEnableInterpolationOverlap ? PaddingSizeDefault : 0;
    }

    public MemoryCachingHgtReaderTileSource(DemFolder demFolder, ShadingAlgorithm algorithm, GraphicFactory graphicsFactory) {
        this(demFolder, algorithm, graphicsFactory, true);
    }

    @Override
    public void applyConfiguration(boolean allowParallel) {
        HgtCache before = currentCache;
        HgtCache latest = latestCache();
        if (allowParallel && latest != null && latest != before) latest.indexOnThread();
    }

    protected HgtCache latestCache() {
        if (demFolder == null || algorithm == null) {
            interruptAndDestroy();
            return null;
        }

        if (isNewCacheNeeded()) {
            synchronized (graphicsFactory) {
                if (isNewCacheNeeded()) {
                    final HgtCache previousCache = this.currentCache;
                    this.currentCache = new HgtCache(demFolder, graphicsFactory, padding, algorithm, CacheMinCount, CacheMaxCount, cacheMaxBytes, recycleEvictedBitmaps);

                    if (previousCache != null) {
                        // Bitmaps still in use by other threads are released when their leases are closed.
                        // The algorithm may be shared with the new cache, so it must not be destroyed here.
                        previousCache.closeMemory();
                    }
                }
            }
        }

        return this.currentCache;
    }

    protected boolean isNewCacheNeeded() {
        return (this.currentCache == null
                || !demFolder.equals(this.currentCache.demFolder)
                || !algorithm.equals(this.currentCache.shadingAlgorithm)
                || cacheMaxBytes != this.currentCache.getCacheMaxBytes()
                || recycleEvictedBitmaps != this.currentCache.isRecycleEvictedBitmaps());
    }

    @Override
    public void prepareOnThread() {
        if (currentCache != null) currentCache.indexOnThread();
    }

    @Override
    public HillshadingBitmap getHillshadingBitmap(int latitudeOfSouthWestCorner, int longitudeOfSouthWestCorner, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws ExecutionException, InterruptedException {

        if (latestCache() == null) {

            return null;
        }

        return this.currentCache.getHillshadingBitmap(latitudeOfSouthWestCorner, longitudeOfSouthWestCorner, zoomLevel, pxPerLat, pxPerLon, color);
    }

    @Override
    public HillshadingBitmapLease acquireHillshadingBitmap(int latitudeOfSouthWestCorner, int longitudeOfSouthWestCorner, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws ExecutionException, InterruptedException {
        final HgtCache cache = latestCache();

        if (cache == null) {
            return null;
        }

        return cache.acquireHillshadingBitmap(latitudeOfSouthWestCorner, longitudeOfSouthWestCorner, zoomLevel, pxPerLat, pxPerLon, color);
    }

    @Override
    public void clearMemory() {
        final HgtCache cache = this.currentCache;

        if (cache != null) {
            cache.clearMemory();
        }
    }

    @Override
    public ShadingAlgorithm getAlgorithm() {
        return algorithm;
    }

    @Override
    public void setAlgorithm(ShadingAlgorithm algorithm) {
        this.algorithm = algorithm;
    }

    @Override
    public boolean isZoomLevelSupported(int zoomLevel, int lat, int lon) {
        boolean retVal = true;

        latestCache();

        if (this.currentCache != null) {
            retVal = this.currentCache.isZoomLevelSupported(zoomLevel, lat, lon);
        }

        return retVal;
    }

    @Override
    public void interruptAndDestroy() {
        final HgtCache cache = currentCache;
        this.currentCache = null;

        if (cache != null) {
            cache.interruptAndDestroy();
        }
    }

    public void setDemFolder(DemFolder demFolder) {
        this.demFolder = demFolder;
    }

    public int getCacheMaxCount() {
        return CacheMaxCount;
    }

    public int getCacheMinCount() {
        return CacheMinCount;
    }

    public long getCacheMaxBytes() {
        return cacheMaxBytes;
    }

    /**
     * @param cacheMaxBytes Maximum size of cached bitmaps. Bitmaps in use may exceed it temporarily. [bytes]
     *                      Default is {@code MAX_MEMORY_MB / 10}.
     */
    public void setCacheMaxBytes(long cacheMaxBytes) {
        this.cacheMaxBytes = cacheMaxBytes;
    }

    @Override
    public boolean isRecycleEvictedBitmaps() {
        return recycleEvictedBitmaps;
    }

    /**
     * @param recycleEvictedBitmaps If {@code true}, bitmaps are recycled as soon as they are evicted from the cache and
     *                              no longer leased (see {@link #acquireHillshadingBitmap}), instead of being left to the
     *                              garbage collector. Bitmaps handed out by {@link #getHillshadingBitmap} are never
     *                              recycled. Default is {@code false}.
     */
    public void setRecycleEvictedBitmaps(boolean recycleEvictedBitmaps) {
        this.recycleEvictedBitmaps = recycleEvictedBitmaps;
    }

    public boolean isEnableInterpolationOverlap() {
        return isEnableInterpolationOverlap;
    }
}
