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

import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mapsforge.core.graphics.HillshadingBitmap;
import org.mapsforge.core.model.BoundingBox;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

public class LeasedBitmapCacheTest {

    private static class FakeBitmap implements HillshadingBitmap {
        final long size;
        final AtomicInteger disposeCount = new AtomicInteger();
        final Object mutex = new Object();

        FakeBitmap(long size) {
            this.size = size;
        }

        boolean isDisposed() {
            return disposeCount.get() > 0;
        }

        @Override
        public long getSizeBytes() {
            return size;
        }

        @Override
        public BoundingBox getAreaRect() {
            return null;
        }

        @Override
        public int getPadding() {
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
            return 1;
        }

        @Override
        public int getWidth() {
            return 1;
        }

        @Override
        public void incrementRefCount() {
        }

        @Override
        public boolean isDestroyed() {
            return isDisposed();
        }

        @Override
        public void scaleTo(int width, int height) {
        }

        @Override
        public void setBackgroundColor(int color) {
        }
    }

    private final List<FakeBitmap> created = new ArrayList<>();
    private final IdentityHashMap<HillshadingBitmap, Integer> disposeCalls = new IdentityHashMap<>();

    private LeasedBitmapCache<String> cache(int minCount, int maxCount, long maxBytes) {
        return new LeasedBitmapCache<>(minCount, maxCount, maxBytes, bitmap -> {
            synchronized (disposeCalls) {
                disposeCalls.merge(bitmap, 1, Integer::sum);
            }
            ((FakeBitmap) bitmap).disposeCount.incrementAndGet();
        });
    }

    /**
     * Lazy like {@link LazyFuture}: calculated by the first get(), size known only afterwards.
     */
    private LeasedBitmapCache.FutureFactory<String> factory(final long size) {
        return key -> {
            final FutureTask<HillshadingBitmap> task = new FutureTask<>((Callable<HillshadingBitmap>) () -> {
                FakeBitmap bitmap = new FakeBitmap(size);
                synchronized (created) {
                    created.add(bitmap);
                }
                return bitmap;
            });
            return new Future<HillshadingBitmap>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    return false;
                }

                @Override
                public boolean isCancelled() {
                    return false;
                }

                @Override
                public boolean isDone() {
                    return task.isDone();
                }

                @Override
                public HillshadingBitmap get() throws InterruptedException, ExecutionException {
                    task.run();
                    return task.get();
                }

                @Override
                public HillshadingBitmap get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException, TimeoutException {
                    task.run();
                    return task.get(timeout, unit);
                }
            };
        };
    }

    @Before
    public void setUp() {
        created.clear();
        disposeCalls.clear();
    }

    @Test
    public void sizeIsBookedOnceCalculatedAndLimitHolds() throws Exception {
        LeasedBitmapCache<String> cache = cache(1, 100, 250);
        for (String key : new String[]{"a", "b", "c", "d"}) {
            cache.acquire(key, factory(100), 100).close();
        }
        // 4 x 100 bytes with a 250 bytes limit: only 2 may stay, the two oldest are disposed
        Assert.assertEquals(200, cache.getTotalBytes());
        Assert.assertEquals(2, cache.getEntryCount());
        Assert.assertTrue(created.get(0).isDisposed());
        Assert.assertTrue(created.get(1).isDisposed());
        Assert.assertFalse(created.get(2).isDisposed());
        Assert.assertFalse(created.get(3).isDisposed());
    }

    @Test
    public void leasedBitmapIsNotDisposedUntilReleased() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 50);
        HillshadingBitmapLease held = cache.acquire("a", factory(100), 100);
        FakeBitmap a = (FakeBitmap) held.getBitmap();
        // Everything else is evicted over the limit, but the leased entry stays intact
        for (String key : new String[]{"b", "c"}) {
            cache.acquire(key, factory(100), 100).close();
        }
        Assert.assertFalse(a.isDisposed());
        Assert.assertEquals(1, cache.getEntryCount());
        held.close();
        // Released while over the limit: disposed now, exactly once
        Assert.assertEquals(1, a.disposeCount.get());
        held.close();
        Assert.assertEquals(1, a.disposeCount.get());
        Assert.assertEquals(0, cache.getEntryCount());
        Assert.assertEquals(0, cache.getTotalBytes());
    }

    @Test
    public void sharedEntryIsDisposedAfterLastLease() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 10);
        HillshadingBitmapLease lease1 = cache.acquire("a", factory(100), 100);
        HillshadingBitmapLease lease2 = cache.acquire("a", factory(100), 100);
        Assert.assertSame(lease1.getBitmap(), lease2.getBitmap());
        Assert.assertEquals(1, created.size());
        lease1.close();
        Assert.assertFalse(created.get(0).isDisposed());
        lease2.close();
        Assert.assertEquals(1, created.get(0).disposeCount.get());
    }

    @Test
    public void clearKeepsLeasedAndCloseDropsAfterRelease() throws Exception {
        LeasedBitmapCache<String> cache = cache(1, 100, 1000);
        cache.acquire("a", factory(10), 10).close();
        HillshadingBitmapLease held = cache.acquire("b", factory(10), 10);
        cache.clear();
        Assert.assertTrue(created.get(0).isDisposed());
        Assert.assertFalse(created.get(1).isDisposed());
        cache.close();
        Assert.assertFalse(created.get(1).isDisposed());
        held.close();
        Assert.assertTrue(created.get(1).isDisposed());
        // After close nothing is retained
        cache.acquire("c", factory(10), 10).close();
        Assert.assertTrue(created.get(2).isDisposed());
        Assert.assertEquals(0, cache.getEntryCount());
    }

    @Test
    public void nullBitmapYieldsNullLeaseAndNoBytes() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 10);
        HillshadingBitmapLease lease = cache.acquire("x", key -> CompletableFuture.completedFuture(null), 0);
        Assert.assertNull(lease);
        Assert.assertNull(cache.acquireUnmanaged("x", key -> CompletableFuture.completedFuture(null), 0));
        Assert.assertEquals(0, cache.getTotalBytes());
    }

    @Test
    public void unmanagedEntriesAreEvictedButNeverDisposed() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 150);
        FakeBitmap a = (FakeBitmap) cache.acquireUnmanaged("a", factory(100), 100);
        Assert.assertEquals(100, cache.getTotalBytes());
        // Evicts "a" (dropped from the cache, no longer counted), but must not dispose it
        cache.acquire("b", factory(100), 100).close();
        Assert.assertFalse(a.isDisposed());
        Assert.assertEquals(1, cache.getEntryCount());
        Assert.assertEquals(100, cache.getTotalBytes());
        cache.close();
        Assert.assertFalse(a.isDisposed());
        Assert.assertTrue(created.get(1).isDisposed());
    }

    @Test
    public void entryHandedOutUnmanagedIsNeverDisposedEvenIfAlsoLeased() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 10);
        HillshadingBitmapLease lease = cache.acquire("a", factory(100), 100);
        Assert.assertSame(lease.getBitmap(), cache.acquireUnmanaged("a", factory(100), 100));
        lease.close();
        // Over the limit, so evicted on release, but an unmanaged caller may still use it
        Assert.assertEquals(0, cache.getEntryCount());
        Assert.assertFalse(created.get(0).isDisposed());
    }

    @Test
    public void spaceIsMadeBeforeCalculation() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 200);
        cache.acquire("a", factory(100), 100).close();
        cache.acquire("b", factory(100), 100).close();
        Assert.assertEquals(200, cache.getTotalBytes());
        // The estimate for "c" does not fit, so the oldest unleased entry is evicted before "c" is calculated
        final AtomicInteger disposedBeforeCalculation = new AtomicInteger(-1);
        HillshadingBitmapLease lease = cache.acquire("c", key -> {
            final FutureTask<HillshadingBitmap> task = new FutureTask<>(() -> {
                disposedBeforeCalculation.set(created.get(0).disposeCount.get());
                return new FakeBitmap(100);
            });
            return new CompletableFuture<HillshadingBitmap>() {
                @Override
                public boolean isDone() {
                    return task.isDone();
                }

                @Override
                public HillshadingBitmap get() throws InterruptedException, ExecutionException {
                    task.run();
                    return task.get();
                }
            };
        }, 100);
        Assert.assertEquals(1, disposedBeforeCalculation.get());
        Assert.assertFalse(created.get(1).isDisposed());
        lease.close();
        Assert.assertEquals(200, cache.getTotalBytes());
    }

    @Test
    public void failedCalculationIsDroppedAndRetried() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 1000);
        final CompletableFuture<HillshadingBitmap> failed = new CompletableFuture<>();
        failed.completeExceptionally(new IllegalStateException("broken DEM file"));
        try {
            cache.acquire("a", key -> failed, 100);
            Assert.fail("expected ExecutionException");
        } catch (ExecutionException expected) {
            // expected
        }
        // The failed entry is dropped, so the next request calculates again
        Assert.assertEquals(0, cache.getEntryCount());
        Assert.assertEquals(0, cache.getTotalBytes());
        HillshadingBitmapLease lease = cache.acquire("a", factory(100), 100);
        Assert.assertNotNull(lease);
        lease.close();
        Assert.assertEquals(1, cache.getEntryCount());
    }

    @Test
    public void calculationFailingForTwoWaitingReadersIsDroppedOnce() throws Exception {
        final LeasedBitmapCache<String> cache = cache(0, 100, 1000);
        final CompletableFuture<HillshadingBitmap> pending = new CompletableFuture<>();
        final CountDownLatch bothWaiting = new CountDownLatch(2);
        final Future<HillshadingBitmap> shared = new CompletableFuture<HillshadingBitmap>() {
            @Override
            public boolean isDone() {
                return pending.isDone();
            }

            @Override
            public HillshadingBitmap get() throws InterruptedException, ExecutionException {
                bothWaiting.countDown();
                return pending.get();
            }
        };
        final AtomicInteger futuresCreated = new AtomicInteger();
        final AtomicInteger failures = new AtomicInteger();
        final ExecutorService pool = Executors.newFixedThreadPool(2);
        for (int i = 0; i < 2; i++) {
            pool.execute(() -> {
                try {
                    cache.acquire("a", key -> {
                        futuresCreated.incrementAndGet();
                        return shared;
                    }, 100);
                } catch (ExecutionException e) {
                    failures.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }
        // Both readers share the one entry and wait on its calculation, then it fails
        Assert.assertTrue(bothWaiting.await(10, TimeUnit.SECONDS));
        pending.completeExceptionally(new IllegalStateException("broken DEM file"));
        pool.shutdown();
        Assert.assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        Assert.assertEquals(1, futuresCreated.get());
        Assert.assertEquals(2, failures.get());
        Assert.assertEquals(0, cache.getEntryCount());
        Assert.assertEquals(0, cache.getTotalBytes());
    }

    @Test
    public void interruptedWaiterReleasesButKeepsTheEntry() throws Exception {
        LeasedBitmapCache<String> cache = cache(0, 100, 1000);
        final Future<HillshadingBitmap> interrupted = new CompletableFuture<HillshadingBitmap>() {
            @Override
            public HillshadingBitmap get() throws InterruptedException {
                throw new InterruptedException("stopped waiting");
            }
        };
        try {
            cache.acquire("a", key -> interrupted, 100);
            Assert.fail("expected InterruptedException");
        } catch (InterruptedException expected) {
            // expected
        }
        // Another reader may still be calculating it, so it stays; but it is no longer referenced
        Assert.assertEquals(1, cache.getEntryCount());
        cache.clear();
        Assert.assertEquals(0, cache.getEntryCount());
    }

    @Test
    public void failingDisposerDoesNotBreakTheCache() throws Exception {
        LeasedBitmapCache<String> cache = new LeasedBitmapCache<>(0, 100, 50, bitmap -> {
            throw new IllegalStateException("dispose failed");
        });
        for (String key : new String[]{"a", "b", "c"}) {
            cache.acquire(key, factory(100), 100).close();
        }
        Assert.assertEquals(0, cache.getEntryCount());
        Assert.assertEquals(0, cache.getTotalBytes());
    }

    @Test
    public void concurrentUseNeverDisposesInUseAndNeverTwice() throws Exception {
        final LeasedBitmapCache<String> cache = cache(1, 1000, 350);
        final AtomicInteger violations = new AtomicInteger();
        final int threads = 8;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int seed = t;
            pool.execute(() -> {
                try {
                    final Random random = new Random(seed);
                    for (int i = 0; i < 2000; i++) {
                        final boolean unmanaged = random.nextInt(20) == 0;
                        final String key = "k" + random.nextInt(12);
                        if (unmanaged) {
                            if (((FakeBitmap) cache.acquireUnmanaged(key, factory(100), 100)).isDisposed()) {
                                violations.incrementAndGet();
                            }
                            continue;
                        }
                        final HillshadingBitmapLease lease = cache.acquire(key, factory(100), 100);
                        if (((FakeBitmap) lease.getBitmap()).isDisposed()) {
                            violations.incrementAndGet();
                        }
                        if (random.nextInt(50) == 0) {
                            cache.clear();
                        }
                        if (((FakeBitmap) lease.getBitmap()).isDisposed()) {
                            violations.incrementAndGet();
                        }
                        lease.close();
                    }
                } catch (Throwable e) {
                    violations.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        Assert.assertTrue(done.await(60, TimeUnit.SECONDS));
        pool.shutdown();
        Assert.assertEquals(0, violations.get());
        synchronized (disposeCalls) {
            for (Integer count : disposeCalls.values()) {
                Assert.assertEquals(1, count.intValue());
            }
        }
        // No leases left: the limit holds
        Assert.assertTrue(cache.getTotalBytes() <= 350);
        cache.close();
        Assert.assertEquals(0, cache.getTotalBytes());
        Assert.assertEquals(0, cache.getEntryCount());
    }

    @Test
    public void leaseReleasesExactlyOnce() {
        final AtomicInteger releases = new AtomicInteger();
        final HillshadingBitmapLease lease = new HillshadingBitmapLease(new FakeBitmap(1), releases::incrementAndGet);
        Assert.assertFalse(lease.isClosed());
        lease.close();
        lease.close();
        Assert.assertTrue(lease.isClosed());
        Assert.assertEquals(1, releases.get());
    }

    @Test
    public void unmanagedLease() {
        Assert.assertNull(HillshadingBitmapLease.unmanaged(null));
        final FakeBitmap bitmap = new FakeBitmap(1);
        final HillshadingBitmapLease lease = HillshadingBitmapLease.unmanaged(bitmap);
        Assert.assertSame(bitmap, lease.getBitmap());
        lease.close();
        Assert.assertTrue(lease.isClosed());
    }

    @Test(expected = IllegalArgumentException.class)
    public void leaseRejectsNullBitmap() {
        new HillshadingBitmapLease(null, null);
    }
}
