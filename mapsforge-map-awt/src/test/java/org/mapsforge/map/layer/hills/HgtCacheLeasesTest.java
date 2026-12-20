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

import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mapsforge.core.graphics.GraphicFactory;
import org.mapsforge.core.graphics.HillshadingBitmap;
import org.mapsforge.core.model.BoundingBox;
import org.mapsforge.map.awt.graphics.AwtGraphicFactory;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@link HgtCache} with eager recycling of evicted bitmaps, using real HGT files and AWT bitmaps.
 */
public class HgtCacheLeasesTest {

    private static final int AXIS_LEN = 120;
    private static final int PADDING = 1;

    /**
     * Delegates to an AWT bitmap and counts disposals (the AWT bitmap itself ignores reference counting).
     */
    private static final class CountingBitmap implements HillshadingBitmap {
        final HillshadingBitmap delegate;
        final AtomicInteger disposeCount = new AtomicInteger();

        CountingBitmap(HillshadingBitmap delegate) {
            this.delegate = delegate;
        }

        @Override
        public BoundingBox getAreaRect() {
            return delegate.getAreaRect();
        }

        @Override
        public int getPadding() {
            return delegate.getPadding();
        }

        @Override
        public long getSizeBytes() {
            return delegate.getSizeBytes();
        }

        @Override
        public Object getMutex() {
            return delegate.getMutex();
        }

        @Override
        public void compress(OutputStream outputStream) throws IOException {
            delegate.compress(outputStream);
        }

        @Override
        public void decrementRefCount() {
            disposeCount.incrementAndGet();
            delegate.decrementRefCount();
        }

        @Override
        public int getHeight() {
            return delegate.getHeight();
        }

        @Override
        public int getWidth() {
            return delegate.getWidth();
        }

        @Override
        public void incrementRefCount() {
            delegate.incrementRefCount();
        }

        @Override
        public boolean isDestroyed() {
            return disposeCount.get() > 0;
        }

        @Override
        public void scaleTo(int width, int height) {
            delegate.scaleTo(width, height);
        }

        @Override
        public void setBackgroundColor(int color) {
            delegate.setBackgroundColor(color);
        }
    }

    private final List<CountingBitmap> created = new ArrayList<>();
    private File demDir;
    private GraphicFactory graphicFactory;

    @Before
    public void setUp() throws IOException {
        demDir = Files.createTempDirectory("hgt-leases").toFile();
        writeHgt(new File(demDir, "N00E000.hgt"));
        writeHgt(new File(demDir, "N00E001.hgt"));
        writeHgt(new File(demDir, "N01E000.hgt"));

        graphicFactory = (GraphicFactory) Proxy.newProxyInstance(GraphicFactory.class.getClassLoader(), new Class<?>[]{GraphicFactory.class}, (proxy, method, args) -> {
            final Object result;
            try {
                result = method.invoke(AwtGraphicFactory.INSTANCE, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if ("createMonoBitmap".equals(method.getName()) && result != null) {
                final CountingBitmap bitmap = new CountingBitmap((HillshadingBitmap) result);
                synchronized (created) {
                    created.add(bitmap);
                }
                return bitmap;
            }
            return result;
        });
    }

    @After
    public void tearDown() {
        final File[] files = demDir.listFiles();
        if (files != null) {
            for (File file : files) {
                Assert.assertTrue(file.delete());
            }
        }
        Assert.assertTrue(demDir.delete());
    }

    private static void writeHgt(File file) throws IOException {
        try (DataOutputStream out = new DataOutputStream(new BufferedOutputStream(new FileOutputStream(file)))) {
            for (int row = 0; row <= AXIS_LEN; row++) {
                for (int col = 0; col <= AXIS_LEN; col++) {
                    out.writeShort((row * 7 + col * 13) % 500);
                }
            }
        }
    }

    private HgtCache cache(long maxBytes, boolean recycleEvictedBitmaps) {
        return new HgtCache(new DemFolderFS(demDir), graphicFactory, PADDING, new SimpleShadingAlgorithm(), 0, 100, maxBytes, recycleEvictedBitmaps);
    }

    private static HillshadingBitmapLease acquire(HgtCache cache, int north, int east) throws Exception {
        return cache.acquireHillshadingBitmap(north, east, 12, 1000, 1000, 0xff000000);
    }

    private long bitmapSize() throws Exception {
        final HgtCache probe = cache(Long.MAX_VALUE, false);
        final long size = probe.getHillshadingBitmap(0, 0, 12, 1000, 1000, 0xff000000).getSizeBytes();
        created.clear();
        Assert.assertTrue(size > 0);
        return size;
    }

    @Test
    public void leasedBitmapIsRecycledOnlyAfterReleaseAndEviction() throws Exception {
        final long size = bitmapSize();
        // Room for one bitmap only
        final HgtCache cache = cache(size + size / 2, true);

        final HillshadingBitmapLease a = acquire(cache, 0, 0);
        final HillshadingBitmapLease b = acquire(cache, 0, 1);
        Assert.assertNotNull(a);
        Assert.assertNotNull(b);
        Assert.assertNotSame(a.getBitmap(), b.getBitmap());

        // Same tile and parameters: same bitmap
        final HillshadingBitmapLease a2 = acquire(cache, 0, 0);
        Assert.assertSame(a.getBitmap(), a2.getBitmap());
        a2.close();

        // Both leased, so nothing is recycled although the limit is exceeded
        Assert.assertEquals(0, ((CountingBitmap) a.getBitmap()).disposeCount.get());
        Assert.assertEquals(0, ((CountingBitmap) b.getBitmap()).disposeCount.get());

        a.close();
        // Over the limit and no longer leased: recycled exactly once
        Assert.assertEquals(1, ((CountingBitmap) a.getBitmap()).disposeCount.get());

        b.close();
        // Within the limit: stays cached
        Assert.assertEquals(0, ((CountingBitmap) b.getBitmap()).disposeCount.get());

        cache.clearMemory();
        Assert.assertEquals(1, ((CountingBitmap) b.getBitmap()).disposeCount.get());
        Assert.assertEquals(1, ((CountingBitmap) a.getBitmap()).disposeCount.get());

        // No data: no lease
        Assert.assertNull(acquire(cache, 5, 5));
    }

    @Test
    public void legacyGetterIsNeverRecycled() throws Exception {
        final long size = bitmapSize();
        final HgtCache cache = cache(size + size / 2, true);

        final CountingBitmap legacy = (CountingBitmap) cache.getHillshadingBitmap(0, 0, 12, 1000, 1000, 0xff000000);
        Assert.assertNotNull(legacy);

        // Evicts the legacy bitmap from the cache...
        acquire(cache, 0, 1).close();
        acquire(cache, 1, 0).close();
        cache.closeMemory();

        // ...but never recycles it, while the leased ones are
        Assert.assertEquals(0, legacy.disposeCount.get());
        Assert.assertEquals(3, created.size());
        Assert.assertEquals(1, created.get(1).disposeCount.get());
        Assert.assertEquals(1, created.get(2).disposeCount.get());
    }

    @Test
    public void defaultCacheNeverRecycles() throws Exception {
        final long size = bitmapSize();
        final HgtCache cache = cache(size + size / 2, false);
        Assert.assertFalse(cache.isRecycleEvictedBitmaps());

        final HillshadingBitmapLease a = acquire(cache, 0, 0);
        acquire(cache, 0, 1).close();
        acquire(cache, 1, 0).close();
        a.close();
        cache.clearMemory();
        cache.interruptAndDestroy();

        Assert.assertEquals(3, created.size());
        for (CountingBitmap bitmap : created) {
            Assert.assertEquals(0, bitmap.disposeCount.get());
        }
    }

    @Test
    public void interruptAndDestroyRecyclesWhatIsNoLongerLeased() throws Exception {
        final HgtCache cache = cache(Long.MAX_VALUE, true);
        acquire(cache, 0, 0).close();
        final HillshadingBitmapLease held = acquire(cache, 0, 1);

        cache.interruptAndDestroy();
        Assert.assertEquals(1, created.get(0).disposeCount.get());
        Assert.assertEquals(0, created.get(1).disposeCount.get());

        held.close();
        Assert.assertEquals(1, created.get(1).disposeCount.get());
    }

    @Test
    public void tileSourceReplacesCacheOnConfigurationChangeAndClosesTheOldOne() throws Exception {
        final MemoryCachingHgtReaderTileSource source = new MemoryCachingHgtReaderTileSource(new DemFolderFS(demDir), new SimpleShadingAlgorithm(), graphicFactory);
        Assert.assertFalse(source.isRecycleEvictedBitmaps());
        source.setRecycleEvictedBitmaps(true);
        Assert.assertTrue(source.isRecycleEvictedBitmaps());

        final HillsRenderConfig config = new HillsRenderConfig(source);
        final HillshadingBitmapLease held = config.acquireShadingTile(0, 0, 12, 1000, 1000, 0xff000000);
        Assert.assertNotNull(held);
        config.acquireShadingTile(0, 1, 12, 1000, 1000, 0xff000000).close();

        // A new limit means a new cache. The old one is closed: unleased bitmaps are recycled, leased ones on release
        source.setCacheMaxBytes(source.getCacheMaxBytes() / 2);
        final HillshadingBitmapLease fresh = config.acquireShadingTile(0, 0, 12, 1000, 1000, 0xff000000);
        Assert.assertNotSame(held.getBitmap(), fresh.getBitmap());
        Assert.assertEquals(1, created.get(1).disposeCount.get());
        Assert.assertEquals(0, ((CountingBitmap) held.getBitmap()).disposeCount.get());

        held.close();
        Assert.assertEquals(1, ((CountingBitmap) held.getBitmap()).disposeCount.get());

        fresh.close();
        config.clearMemory();
        Assert.assertEquals(1, ((CountingBitmap) fresh.getBitmap()).disposeCount.get());
    }
}
