package dev.rsgo.resvg4j;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests verifying Cleaner/read-lock mutual exclusion, NativeLoader integrity checks,
 * and closeDefaultRenderer() lifecycle behavior.
 */
class ResvgLifecycleAndSafetyTest {

    @Test
    void documentCleanerAndCloseWaitForInFlightReadAndReleaseExactlyOnce() throws Exception {
        CountDownLatch enteredRender = new CountDownLatch(1);
        CountDownLatch allowRenderFinish = new CountDownLatch(1);
        AtomicInteger destroyCount = new AtomicInteger();

        NativeBridge blockingBridge = new StubBridge() {
            @Override
            public byte[] renderToPng(
                    long docHandle,
                    int fitType,
                    double fitValue,
                    int backgroundArgb,
                    int maxDimension,
                    long maxPixels
            ) {
                enteredRender.countDown();
                try {
                    assertTrue(allowRenderFinish.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return new byte[]{1, 2, 3};
            }

            @Override
            public void destroyDocument(long docHandle) {
                destroyCount.incrementAndGet();
            }
        };

        ResvgDocument doc = new ResvgDocument(blockingBridge, 42L, 0, 16_384, ResvgRenderer.DEFAULT_MAX_IMAGE_PIXELS);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<byte[]> readerFuture = pool.submit(() -> doc.renderToPng(FitTo.original()));
            assertTrue(enteredRender.await(5, TimeUnit.SECONDS));

            // Close (invoking Cleanable.clean -> NativeState.run) MUST block until reader exits readLock
            Future<?> closeFuture = pool.submit(doc::close);
            Thread.sleep(100);
            assertFalse(closeFuture.isDone(), "Close/Cleaner must wait while native render is in flight");
            assertEquals(0, destroyCount.get(), "Native handle must not be destroyed while reader holds readLock");

            allowRenderFinish.countDown();
            assertArrayEquals(new byte[]{1, 2, 3}, readerFuture.get(5, TimeUnit.SECONDS));
            closeFuture.get(5, TimeUnit.SECONDS);

            doc.close();
            assertEquals(1, destroyCount.get(), "Native document handle must be destroyed exactly once");
        } finally {
            allowRenderFinish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void rendererCleanerAndCloseWaitForInFlightParseAndReleaseExactlyOnce() throws Exception {
        CountDownLatch enteredParse = new CountDownLatch(1);
        CountDownLatch allowParseFinish = new CountDownLatch(1);
        AtomicInteger destroyOptsCount = new AtomicInteger();

        NativeBridge blockingBridge = new StubBridge() {
            @Override
            public long parseSvg(long optionsHandle, byte[] svgData) {
                enteredParse.countDown();
                try {
                    assertTrue(allowParseFinish.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return 99L;
            }

            @Override
            public void destroyOptions(long optionsHandle) {
                destroyOptsCount.incrementAndGet();
            }
        };

        ResvgRenderer renderer = new ResvgRenderer(
                blockingBridge,
                7L,
                0,
                16_384,
                ResvgRenderer.DEFAULT_MAX_IMAGE_PIXELS
        );
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ResvgDocument> parseFuture = pool.submit(
                    () -> renderer.parse("<svg/>".getBytes(StandardCharsets.UTF_8)));
            assertTrue(enteredParse.await(5, TimeUnit.SECONDS));

            Future<?> closeFuture = pool.submit(renderer::close);
            Thread.sleep(100);
            assertFalse(closeFuture.isDone(), "Renderer close/Cleaner must wait while parseSvg is in flight");
            assertEquals(0, destroyOptsCount.get(), "Options handle must not be destroyed during active parseSvg");

            allowParseFinish.countDown();
            try (ResvgDocument doc = parseFuture.get(5, TimeUnit.SECONDS)) {
                assertFalse(doc.isClosed());
            }
            closeFuture.get(5, TimeUnit.SECONDS);

            renderer.close();
            assertEquals(1, destroyOptsCount.get(), "Native options handle must be destroyed exactly once");
        } finally {
            allowParseFinish.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void nativeLoaderVerifyExtractedFileRejectsSameLengthTamperingAndSymlinks(@TempDir Path tempDir) throws Exception {
        byte[] original = "resvg4j-test-native-payload-1234567890".getBytes(StandardCharsets.UTF_8);
        byte[] expectedHash = MessageDigest.getInstance("SHA-256").digest(original);

        Path regular = tempDir.resolve("libresvg4j.bin");
        Files.write(regular, original);
        assertTrue(NativeLoader.verifyExtractedFile(regular, expectedHash));

        // Corrupt 1 byte while preserving exact file length
        byte[] tampered = original.clone();
        tampered[5] ^= 0x01;
        assertEquals(original.length, tampered.length);
        Files.write(regular, tampered);
        assertFalse(NativeLoader.verifyExtractedFile(regular, expectedHash),
                "Same-length 1-byte tampering must fail full SHA-256 verification");

        // Restore valid file and create a symbolic link pointing to it
        Files.write(regular, original);
        assertTrue(NativeLoader.verifyExtractedFile(regular, expectedHash));

        Path symlink = tempDir.resolve("symlink-libresvg4j.bin");
        try {
            Files.createSymbolicLink(symlink, regular);
            assertFalse(NativeLoader.verifyExtractedFile(symlink, expectedHash),
                    "Symbolic links must be rejected by NOFOLLOW_LINKS verification");
        } catch (UnsupportedOperationException | SecurityException ignored) {
            // Symlink creation may require elevated privileges on some Windows environments
        }
    }

    @Test
    void closeDefaultRendererReleasesAndLazilyReinitializes() {
        String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\">"
                + "<rect width=\"16\" height=\"16\" fill=\"#0000ff\"/></svg>";

        byte[] first = Resvg.renderToPng(svg);
        Resvg.closeDefaultRenderer();
        Resvg.closeDefaultRenderer(); // idempotent

        byte[] second = Resvg.renderToPng(svg);
        assertArrayEquals(first, second);
        Resvg.closeDefaultRenderer();
    }

    private abstract static class StubBridge implements NativeBridge {
        @Override
        public String backendName() {
            return "STUB";
        }

        @Override
        public long createOptions(
                float dpi,
                String defaultFontFamily,
                boolean loadSystemFonts,
                int maxInputBytes,
                int maxImageDimension,
                long maxImagePixels
        ) {
            return 1L;
        }

        @Override
        public void loadFontData(long optionsHandle, byte[] fontData) {
        }

        @Override
        public void loadFontFile(long optionsHandle, String fontPath) {
        }

        @Override
        public void loadFontsDir(long optionsHandle, String dirPath) {
        }

        @Override
        public void destroyOptions(long optionsHandle) {
        }

        @Override
        public long parseSvg(long optionsHandle, byte[] svgData) {
            return 2L;
        }

        @Override
        public float getDocumentWidth(long docHandle) {
            return 10f;
        }

        @Override
        public float getDocumentHeight(long docHandle) {
            return 10f;
        }

        @Override
        public void destroyDocument(long docHandle) {
        }

        @Override
        public byte[] renderToPng(
                long docHandle,
                int fitType,
                double fitValue,
                int backgroundArgb,
                int maxDimension,
                long maxPixels
        ) {
            return new byte[0];
        }

        @Override
        public byte[] renderToRgba(
                long docHandle,
                int fitType,
                double fitValue,
                int backgroundArgb,
                int maxDimension,
                long maxPixels,
                int[] outDimensions
        ) {
            return new byte[0];
        }
    }
}
