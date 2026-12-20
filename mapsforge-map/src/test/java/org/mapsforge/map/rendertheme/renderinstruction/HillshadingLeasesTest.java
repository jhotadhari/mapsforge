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
package org.mapsforge.map.rendertheme.renderinstruction;

import org.junit.Assert;
import org.junit.Test;
import org.mapsforge.core.graphics.HillshadingBitmap;
import org.mapsforge.core.model.BoundingBox;
import org.mapsforge.map.layer.hills.HillsRenderConfig;
import org.mapsforge.map.layer.hills.HillshadingBitmapLease;
import org.mapsforge.map.layer.hills.ShadeTileSource;
import org.mapsforge.map.layer.hills.ShadingAlgorithm;

import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Routing of hill shading bitmap requests with and without recycling.
 */
public class HillshadingLeasesTest {

    private static final class FakeBitmap implements HillshadingBitmap {
        private final Object mutex = new Object();

        @Override
        public BoundingBox getAreaRect() {
            return null;
        }

        @Override
        public int getPadding() {
            return 1;
        }

        @Override
        public long getSizeBytes() {
            return 1;
        }

        @Override
        public Object getMutex() {
            return mutex;
        }

        @Override
        public void compress(OutputStream outputStream) {
        }

        @Override
        public void decrementRefCount() {
        }

        @Override
        public int getHeight() {
            return 3;
        }

        @Override
        public int getWidth() {
            return 3;
        }

        @Override
        public void incrementRefCount() {
        }

        @Override
        public boolean isDestroyed() {
            return false;
        }

        @Override
        public void scaleTo(int width, int height) {
        }

        @Override
        public void setBackgroundColor(int color) {
        }
    }

    /**
     * Counts calls of the legacy and the leasing method, and releases of leases it handed out.
     */
    private static final class FakeTileSource implements ShadeTileSource {
        final boolean recycle;
        final AtomicInteger legacyCalls = new AtomicInteger();
        final AtomicInteger leaseCalls = new AtomicInteger();
        final AtomicInteger releases = new AtomicInteger();

        FakeTileSource(boolean recycle) {
            this.recycle = recycle;
        }

        @Override
        public void prepareOnThread() {
        }

        @Override
        public HillshadingBitmap getHillshadingBitmap(int lat, int lon, int zoomLevel, double pxPerLat, double pxPerLon, int color) {
            legacyCalls.incrementAndGet();
            return new FakeBitmap();
        }

        @Override
        public HillshadingBitmapLease acquireHillshadingBitmap(int lat, int lon, int zoomLevel, double pxPerLat, double pxPerLon, int color) {
            leaseCalls.incrementAndGet();
            return new HillshadingBitmapLease(new FakeBitmap(), releases::incrementAndGet);
        }

        @Override
        public boolean isRecycleEvictedBitmaps() {
            return recycle;
        }

        @Override
        public void applyConfiguration(boolean allowParallel) {
        }

        @Override
        public ShadingAlgorithm getAlgorithm() {
            return null;
        }

        @Override
        public void setAlgorithm(ShadingAlgorithm algorithm) {
        }

        @Override
        public boolean isZoomLevelSupported(int zoomLevel, int lat, int lon) {
            return true;
        }

        @Override
        public void interruptAndDestroy() {
        }
    }

    private static Hillshading hillshading(final AtomicInteger merges, final boolean failMerge) {
        return new Hillshading((byte) 0, (byte) 20, 128, 0xff000000, (byte) 5, 0, null) {
            @Override
            protected void mergePaddingOnBitmap(HillshadingBitmap center, HillshadingBitmap neighbor, HillshadingBitmap.Border border, int padding) {
                merges.incrementAndGet();
                if (failMerge) {
                    throw new IllegalStateException("merge failed");
                }
            }
        };
    }

    @Test
    public void withoutRecyclingTheLegacyMethodsAreUsed() throws Exception {
        final FakeTileSource source = new FakeTileSource(false);
        final AtomicInteger overrideCalls = new AtomicInteger();
        // A subclass overriding the legacy method must still be honored
        final HillsRenderConfig config = new HillsRenderConfig(source) {
            @Override
            public HillshadingBitmap getShadingTile(int lat, int lon, int zoomLevel, double pxPerLat, double pxPerLon, int color) throws java.util.concurrent.ExecutionException, InterruptedException {
                overrideCalls.incrementAndGet();
                return super.getShadingTile(lat, lon, zoomLevel, pxPerLat, pxPerLon, color);
            }
        };
        Assert.assertFalse(config.isRecycleEvictedBitmaps());

        final HillshadingBitmapLease lease = config.acquireShadingTile(0, 0, 12, 100, 100, 0);
        Assert.assertNotNull(lease);
        lease.close();
        Assert.assertEquals(1, overrideCalls.get());
        Assert.assertEquals(1, source.legacyCalls.get());
        Assert.assertEquals(0, source.leaseCalls.get());

        final AtomicInteger merges = new AtomicInteger();
        hillshading(merges, false).mergeNeighbor(new FakeBitmap(), 1, config, HillshadingBitmap.Border.NORTH, 0, 0, 12, 100, 100, 0);
        Assert.assertEquals(1, merges.get());
        Assert.assertEquals(2, overrideCalls.get());
        Assert.assertEquals(0, source.leaseCalls.get());
    }

    @Test
    public void withRecyclingLeasesAreUsedAndReleased() throws Exception {
        final FakeTileSource source = new FakeTileSource(true);
        final HillsRenderConfig config = new HillsRenderConfig(source);
        Assert.assertTrue(config.isRecycleEvictedBitmaps());

        final HillshadingBitmapLease lease = config.acquireShadingTile(0, 0, 12, 100, 100, 0);
        Assert.assertEquals(1, source.leaseCalls.get());
        Assert.assertEquals(0, source.legacyCalls.get());
        lease.close();
        Assert.assertEquals(1, source.releases.get());

        final AtomicInteger merges = new AtomicInteger();
        hillshading(merges, false).mergeNeighbor(new FakeBitmap(), 1, config, HillshadingBitmap.Border.EAST, 0, 0, 12, 100, 100, 0);
        Assert.assertEquals(1, merges.get());
        Assert.assertEquals(2, source.leaseCalls.get());
        Assert.assertEquals(2, source.releases.get());
        Assert.assertEquals(0, source.legacyCalls.get());
    }

    @Test
    public void neighborLeaseIsReleasedWhenMergingFails() {
        final FakeTileSource source = new FakeTileSource(true);
        final HillsRenderConfig config = new HillsRenderConfig(source);

        final AtomicInteger merges = new AtomicInteger();
        try {
            hillshading(merges, true).mergeNeighbor(new FakeBitmap(), 1, config, HillshadingBitmap.Border.WEST, 0, 0, 12, 100, 100, 0);
            Assert.fail("expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // expected
        }
        Assert.assertEquals(1, merges.get());
        Assert.assertEquals(1, source.leaseCalls.get());
        Assert.assertEquals(1, source.releases.get());
    }
}
