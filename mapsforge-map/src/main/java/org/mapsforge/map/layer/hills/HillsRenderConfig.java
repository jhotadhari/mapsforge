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
 * Mutable frontend for the hill shading cache/processing in {@link HgtCache}
 * <p>All changes are lazily applied when a tile is requested with {@link #getShadingTile}, which includes a full reindex of the .hgt files.
 * Eager indexing on a dedicated thread can be triggered with {@link #indexOnThread} (e.g. after a configuration change or during setup)</p>
 */
public class HillsRenderConfig {

    protected final ShadeTileSource tileSource;
    protected volatile float magnitudeScaleFactor = 1f;
    protected volatile int color = 0;
    protected volatile boolean external;

    public HillsRenderConfig(ShadeTileSource tileSource) {
        this.tileSource = tileSource;
    }

    /**
     * call after initialization, after a set of changes to the settable properties or after forceReindex to initiate background indexing
     */
    public HillsRenderConfig indexOnThread() {
        ShadeTileSource cache = tileSource;
        if (cache != null) cache.applyConfiguration(true);
        return this;
    }

    /**
     * @param latitudeOfSouthWestCorner  tile ID latitude (southwest corner, as customary in .hgt)
     * @param longitudeOfSouthWestCorner tile ID longitude (southwest corner, as customary in .hgt)
     * @param zoomLevel                  Zoom level
     * @param pxPerLat                   Tile pixels per degree of latitude (to determine shading quality requirements)
     * @param pxPerLon                   Tile pixels per degree of longitude (to determine shading quality requirements)
     * @param color                      Hill shading tinting color
     * @return
     * @throws ExecutionException
     * @throws InterruptedException
     */
    public HillshadingBitmap getShadingTile(int latitudeOfSouthWestCorner, int longitudeOfSouthWestCorner, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws ExecutionException, InterruptedException {
        ShadeTileSource tileSource = this.tileSource;
        if (tileSource == null) return null;

        HillshadingBitmap ret = tileSource.getHillshadingBitmap(latitudeOfSouthWestCorner, longitudeOfSouthWestCorner, zoomLevel, pxPerLat, pxPerLon, color);

        return ret;
    }

    /**
     * Like {@link #getShadingTile}, but returns a lease that must be closed when the bitmap is no longer used
     * (drawn, or merged into a neighbor). This allows the tile source to recycle bitmaps that are no longer in use,
     * see {@link MemoryCachingHgtReaderTileSource#setRecycleEvictedBitmaps(boolean)}.
     * <p>
     * If the tile source does not recycle bitmaps, this wraps {@link #getShadingTile} in an unmanaged lease.
     *
     * @return A lease on the bitmap, or null if there is no data.
     */
    public HillshadingBitmapLease acquireShadingTile(int latitudeOfSouthWestCorner, int longitudeOfSouthWestCorner, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws ExecutionException, InterruptedException {
        ShadeTileSource tileSource = this.tileSource;
        if (tileSource == null) return null;

        if (!tileSource.isRecycleEvictedBitmaps()) {
            return HillshadingBitmapLease.unmanaged(getShadingTile(latitudeOfSouthWestCorner, longitudeOfSouthWestCorner, zoomLevel, pxPerLat, pxPerLon, color));
        }

        return tileSource.acquireHillshadingBitmap(latitudeOfSouthWestCorner, longitudeOfSouthWestCorner, zoomLevel, pxPerLat, pxPerLon, color);
    }

    /**
     * @return Whether the tile source may recycle bitmaps once their leases are closed.
     */
    public boolean isRecycleEvictedBitmaps() {
        ShadeTileSource tileSource = this.tileSource;
        return tileSource != null && tileSource.isRecycleEvictedBitmaps();
    }

    /**
     * Release cached bitmaps that are not in use, e.g. on memory pressure.
     */
    public void clearMemory() {
        ShadeTileSource tileSource = this.tileSource;
        if (tileSource != null) tileSource.clearMemory();
    }

    public float getMagnitudeScaleFactor() {
        return magnitudeScaleFactor;
    }

    /**
     * Increase (&gt;1) or decrease (&lt;1) the hill shading magnitude relative to the value set in themes
     * <p>When designing a theme, this should be one</p>
     */
    public HillsRenderConfig setMagnitudeScaleFactor(float magnitudeScaleFactor) {
        this.magnitudeScaleFactor = magnitudeScaleFactor;
        return this;
    }

    /**
     * @return Color used for hill shading. Zero means that the hill shading color from a render theme is used,
     * or the default color (black) if the theme color is also not set.
     * <p>
     * Note: The alpha component is supported. It is combined with the {@code magnitude} value that you can manipulate
     * by calling {@link #setMagnitudeScaleFactor(float)}.
     */
    public int getColor() {
        return color;
    }

    /**
     * @param color Color to use for hill shading. Set to zero (the default) to use the hill shading color from a render theme.
     *              If the theme color is also not set, the default color will be used (black).
     *              <p>
     *              Note: The alpha component is supported. It is combined with the {@code magnitude} value that you can manipulate
     *              by calling {@link #setMagnitudeScaleFactor(float)}.
     * @return this (for chaining).
     */
    public HillsRenderConfig setColor(int color) {
        this.color = color;
        return this;
    }

    /**
     * @return Use in external hillshading tile layer.
     */
    public boolean isExternal() {
        return external;
    }

    /**
     * Use in external hillshading tile layer.
     */
    public HillsRenderConfig setExternal(boolean external) {
        this.external = external;
        return this;
    }

    /**
     * @return {@code true} if the shading algorithm supports practically the entire zoom range, so it should not be artificially limited.
     * Only the {@link AdaptiveClasyHillShading} algorithm is in this category for now.
     * @see AdaptiveClasyHillShading
     */
    public boolean isWideZoomRange() {
        return tileSource.getAlgorithm() instanceof IAdaptiveHillShading;
    }

    /**
     * @return {@code true} if the shading algorithm supports practically the entire zoom range, so it should not be artificially limited.
     * Only the {@link AdaptiveClasyHillShading} algorithm is in this category for now.
     * @see AdaptiveClasyHillShading
     */
    public boolean isAdaptiveZoomEnabled() {
        return tileSource.getAlgorithm() instanceof IAdaptiveHillShading && ((IAdaptiveHillShading) tileSource.getAlgorithm()).isAdaptiveZoomEnabled();
    }

    public boolean isZoomLevelSupported(int zoomLevel, int lat, int lon) {
        return tileSource.isZoomLevelSupported(zoomLevel, lat, lon);
    }

    public void interruptAndDestroy() {
        tileSource.interruptAndDestroy();
    }
}
