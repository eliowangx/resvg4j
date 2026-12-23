package dev.rsgo.resvg4j;

import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class ResvgConcurrencyTest {

    private static final String COMPLEX_SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="240" height="120" viewBox="0 0 240 120">
              <defs>
                <linearGradient id="g" x1="0" y1="0" x2="1" y2="1">
                  <stop offset="0%" stop-color="#2563eb"/>
                  <stop offset="100%" stop-color="#10b981"/>
                </linearGradient>
              </defs>
              <rect x="4" y="4" width="232" height="112" rx="16" fill="url(#g)"/>
              <circle cx="60" cy="60" r="28" fill="#ffffff" fill-opacity="0.6"/>
              <text x="104" y="68" font-size="22" fill="#ffffff">并发测试 OK</text>
            </svg>
            """;

    @Test
    void concurrentMultiThreadedRenderingWithSharedRenderer() throws Exception {
        int threads = 8;
        int iterationsPerThread = 40;

        try (ResvgRenderer renderer = ResvgRenderer.builder()
                .loadSystemFonts(true)
                .backgroundColor(0xFFFFFFFF)
                .build()) {

            byte[] expectedPng = renderer.renderToPng(COMPLEX_SVG, FitTo.width(360));
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();

            try {
                for (int t = 0; t < threads; t++) {
                    final int threadId = t;
                    futures.add(pool.submit((Callable<Void>) () -> {
                        startGate.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < iterationsPerThread; i++) {
                            if ((i + threadId) % 2 == 0) {
                                byte[] png = renderer.renderToPng(COMPLEX_SVG, FitTo.width(360));
                                assertArrayEquals(expectedPng, png, "Non-deterministic PNG bytes under concurrency");
                            } else {
                                BufferedImage img = renderer.renderToImage(COMPLEX_SVG, FitTo.scale(1.5f));
                                assertEquals(360, img.getWidth());
                                assertEquals(180, img.getHeight());
                            }
                        }
                        return null;
                    }));
                }

                startGate.countDown();
                for (Future<Void> f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void concurrentMultiThreadedRenderingWithSharedDocument() throws Exception {
        int threads = 8;
        int iterationsPerThread = 50;

        try (ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(false).build();
             ResvgDocument doc = renderer.parse(COMPLEX_SVG)) {

            byte[] expectedThumb = doc.renderToPng(FitTo.width(120));
            byte[] expectedHd = doc.renderToPng(FitTo.scale(2.0f));

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch startGate = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();

            try {
                for (int t = 0; t < threads; t++) {
                    final int threadId = t;
                    futures.add(pool.submit((Callable<Void>) () -> {
                        startGate.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < iterationsPerThread; i++) {
                            if ((i + threadId) % 2 == 0) {
                                assertTrue(Arrays.equals(expectedThumb, doc.renderToPng(FitTo.width(120))));
                            } else {
                                assertTrue(Arrays.equals(expectedHd, doc.renderToPng(FitTo.scale(2.0f))));
                            }
                        }
                        return null;
                    }));
                }

                startGate.countDown();
                for (Future<Void> f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void concurrentRepeatedCloseIsIdempotentWithoutDoubleFree() throws Exception {
        int threads = 16;
        int rounds = 40;
        ExecutorService pool = Executors.newFixedThreadPool(threads);

        try {
            for (int r = 0; r < rounds; r++) {
                ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(false).build();
                ResvgDocument doc = renderer.parse(COMPLEX_SVG);
                CountDownLatch gate = new CountDownLatch(1);
                List<Future<Void>> futures = new ArrayList<>();

                for (int t = 0; t < threads; t++) {
                    futures.add(pool.submit((Callable<Void>) () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        doc.close();
                        renderer.close();
                        return null;
                    }));
                }

                gate.countDown();
                for (Future<Void> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
                assertTrue(doc.isClosed());
                assertTrue(renderer.isClosed());
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentRenderRacingWithCloseNeverCrashesJvm() throws Exception {
        int readerThreads = 8;
        int rounds = 20;
        ExecutorService pool = Executors.newFixedThreadPool(readerThreads + 1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejectedAfterClose = new AtomicInteger();

        try {
            for (int r = 0; r < rounds; r++) {
                ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(false).build();
                ResvgDocument doc = renderer.parse(COMPLEX_SVG);
                CountDownLatch gate = new CountDownLatch(1);
                List<Future<Void>> futures = new ArrayList<>();

                for (int t = 0; t < readerThreads; t++) {
                    futures.add(pool.submit((Callable<Void>) () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < 10; i++) {
                            try {
                                byte[] png = doc.renderToPng(FitTo.width(120));
                                assertNotNull(png);
                                succeeded.incrementAndGet();
                            } catch (IllegalStateException expected) {
                                rejectedAfterClose.incrementAndGet();
                            }
                        }
                        return null;
                    }));
                }

                futures.add(pool.submit((Callable<Void>) () -> {
                    gate.await(10, TimeUnit.SECONDS);
                    Thread.yield();
                    doc.close();
                    renderer.close();
                    return null;
                }));

                gate.countDown();
                for (Future<Void> f : futures) {
                    f.get(30, TimeUnit.SECONDS);
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertTrue(succeeded.get() + rejectedAfterClose.get() > 0);
    }
}
