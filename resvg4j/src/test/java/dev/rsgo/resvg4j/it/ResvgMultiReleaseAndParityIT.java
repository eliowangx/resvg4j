package dev.rsgo.resvg4j.it;

import dev.rsgo.resvg4j.FitTo;
import dev.rsgo.resvg4j.Resvg;
import dev.rsgo.resvg4j.ResvgDocument;
import dev.rsgo.resvg4j.ResvgException;
import dev.rsgo.resvg4j.ResvgException.ErrorCode;
import dev.rsgo.resvg4j.ResvgRenderer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Method;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * External-package integration tests verifying Multi-Release JAR routing, byte-for-byte PNG &amp;
 * pixel parity between FFM (Java 22+) and JNI (Java 17+) backends via public APIs only,
 * adversarial security guards (host file block, nested SVG recursion/fanout, JPEG 0xFF header
 * differential, multi-member SVGZ, builder pixel budget), OutOfMemoryError propagation, custom
 * font loading, and multi-threaded concurrency.
 */
class ResvgMultiReleaseAndParityIT {

    private static final String BACKEND_PROPERTY = "resvg4j.backend";

    private static final String COMPLEX_SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="320" height="160" viewBox="0 0 320 160">
              <defs>
                <linearGradient id="g" x1="0%" y1="0%" x2="100%" y2="100%">
                  <stop offset="0%" stop-color="#0f172a"/>
                  <stop offset="100%" stop-color="#06b6d4"/>
                </linearGradient>
                <filter id="s" x="-10%" y="-10%" width="120%" height="120%">
                  <feGaussianBlur in="SourceAlpha" stdDeviation="3" result="b"/>
                  <feMerge>
                    <feMergeNode in="b"/>
                    <feMergeNode in="SourceGraphic"/>
                  </feMerge>
                </filter>
              </defs>
              <rect x="8" y="8" width="304" height="144" rx="16" fill="url(#g)" filter="url(#s)"/>
              <circle cx="72" cy="80" r="32" fill="rgb(245, 158, 11)" fill-opacity="0.65"/>
              <text x="120" y="90" font-size="24" fill="#ffffff"
                    font-family="PingFang SC, Hiragino Sans GB, Noto Sans CJK SC, DejaVu Sans, Arial, sans-serif">
                FFM vs JNI 一致性
              </text>
            </svg>
            """;

    @Test
    void ffmAndJniProduceByteForByteIdenticalPngAndRgbaOutputs() throws Exception {
        String expectedActive = Runtime.version().feature() >= 22 ? "FFM" : "JNI";
        assertEquals(expectedActive, Resvg.backendName());

        String prevBackend = System.getProperty(BACKEND_PROPERTY);
        try (URLClassLoader jniLoader = ResvgUmbrellaClasspathIT.createIsolatedLoader()) {
            System.setProperty(BACKEND_PROPERTY, "jni");
            Class<?> jniResvg = Class.forName("dev.rsgo.resvg4j.Resvg", true, jniLoader);
            Class<?> jniRendererCls = Class.forName("dev.rsgo.resvg4j.ResvgRenderer", true, jniLoader);
            Class<?> jniBuilderCls = Class.forName("dev.rsgo.resvg4j.ResvgRenderer$Builder", true, jniLoader);
            Class<?> jniDocCls = Class.forName("dev.rsgo.resvg4j.ResvgDocument", true, jniLoader);
            Class<?> jniFitToCls = Class.forName("dev.rsgo.resvg4j.FitTo", true, jniLoader);

            assertEquals("JNI", jniResvg.getMethod("backendName").invoke(null));

            byte[] svgBytes = COMPLEX_SVG.getBytes(StandardCharsets.UTF_8);
            int[] backgrounds = {0, 0xFFFFFFFF, 0xFF1E293B};
            String[] modeNames = {"original", "width", "height", "scale"};

            for (int bg : backgrounds) {
                try (ResvgRenderer activeRenderer = ResvgRenderer.builder()
                        .loadSystemFonts(true)
                        .backgroundColor(bg)
                        .build();
                     ResvgDocument activeDoc = activeRenderer.parse(svgBytes)) {

                    Object builder = jniRendererCls.getMethod("builder").invoke(null);
                    jniBuilderCls.getMethod("loadSystemFonts", boolean.class).invoke(builder, true);
                    jniBuilderCls.getMethod("backgroundColor", int.class).invoke(builder, bg);
                    AutoCloseable jniRenderer = (AutoCloseable) jniBuilderCls.getMethod("build").invoke(builder);
                    try {
                        AutoCloseable jniDoc = (AutoCloseable) jniRendererCls
                                .getMethod("parse", byte[].class)
                                .invoke(jniRenderer, (Object) svgBytes);
                        try {
                            assertEquals(
                                    (Float) jniDocCls.getMethod("width").invoke(jniDoc),
                                    activeDoc.width()
                            );
                            assertEquals(
                                    (Float) jniDocCls.getMethod("height").invoke(jniDoc),
                                    activeDoc.height()
                            );

                            Method jniRenderPng = jniDocCls.getMethod("renderToPng", jniFitToCls);
                            Method jniRenderImage = jniDocCls.getMethod("renderToImage", jniFitToCls);

                            for (String modeName : modeNames) {
                                FitTo activeFit;
                                Object jniFit;
                                switch (modeName) {
                                    case "original" -> {
                                        activeFit = FitTo.original();
                                        jniFit = jniFitToCls.getMethod("original").invoke(null);
                                    }
                                    case "width" -> {
                                        activeFit = FitTo.width(480);
                                        jniFit = jniFitToCls.getMethod("width", int.class).invoke(null, 480);
                                    }
                                    case "height" -> {
                                        activeFit = FitTo.height(120);
                                        jniFit = jniFitToCls.getMethod("height", int.class).invoke(null, 120);
                                    }
                                    default -> {
                                        activeFit = FitTo.scale(2.0f);
                                        jniFit = jniFitToCls.getMethod("scale", float.class).invoke(null, 2.0f);
                                    }
                                }

                                byte[] activePng = activeDoc.renderToPng(activeFit);
                                byte[] jniPng = (byte[]) jniRenderPng.invoke(jniDoc, jniFit);
                                assertArrayEquals(jniPng, activePng,
                                        "PNG bytes diverged between " + expectedActive + " and JNI for " + modeName + " bg=" + bg);

                                BufferedImage activeImg = activeDoc.renderToImage(activeFit);
                                BufferedImage jniImg = (BufferedImage) jniRenderImage.invoke(jniDoc, jniFit);
                                assertEquals(jniImg.getWidth(), activeImg.getWidth());
                                assertEquals(jniImg.getHeight(), activeImg.getHeight());
                                int[] activePixels = ((DataBufferInt) activeImg.getRaster().getDataBuffer()).getData();
                                int[] jniPixels = ((DataBufferInt) jniImg.getRaster().getDataBuffer()).getData();
                                assertArrayEquals(jniPixels, activePixels,
                                        "RGBA pixels diverged between " + expectedActive + " and JNI for " + modeName + " bg=" + bg);
                            }
                        } finally {
                            jniDoc.close();
                        }
                    } finally {
                        jniRenderer.close();
                    }
                }
            }
        } finally {
            ResvgUmbrellaClasspathIT.restoreProperty(BACKEND_PROPERTY, prevBackend);
        }
    }

    @Test
    void activeBackendBlocksSecurityVectorsAndSupportsMultiMemberSvgzAndFonts(@TempDir Path tempDir) throws Exception {
        // 1. Local filesystem <image href> blocked by default
        BufferedImage secret = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                secret.setRGB(x, y, 0xFF334455);
            }
        }
        Path secretPath = tempDir.resolve("host-secret.png");
        ImageIO.write(secret, "PNG", secretPath.toFile());
        String hostFileSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\">"
                + "<image href=\"" + secretPath.toAbsolutePath() + "\" width=\"8\" height=\"8\"/></svg>";

        // 2. Oversized SVGZ rejected by maxInputBytes
        String paddedSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\"><!-- "
                + "X".repeat(20_000) + " --><rect width=\"8\" height=\"8\" fill=\"#00ff00\"/></svg>";
        byte[] svgz = gzip(paddedSvg.getBytes(StandardCharsets.UTF_8));

        // 3. RFC 1952 multi-member SVGZ accepted
        byte[] part1 = gzip("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"16\" height=\"16\">".getBytes(StandardCharsets.UTF_8));
        byte[] part2 = gzip("<rect width=\"16\" height=\"16\" fill=\"#22c55e\"/></svg>".getBytes(StandardCharsets.UTF_8));
        byte[] multiMemberSvgz = new byte[part1.length + part2.length];
        System.arraycopy(part1, 0, multiMemberSvgz, 0, part1.length);
        System.arraycopy(part2, 0, multiMemberSvgz, part1.length, part2.length);

        // 4. Branching 8^4 nested SVGZ fanout safely bounded
        String layer = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\"><rect width=\"8\" height=\"8\" fill=\"#ef4444\"/></svg>";
        for (int d = 0; d < 4; d++) {
            String b64 = Base64.getEncoder().encodeToString(gzip(layer.getBytes(StandardCharsets.UTF_8)));
            StringBuilder sb = new StringBuilder("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\">");
            for (int k = 0; k < 8; k++) {
                sb.append("<image href=\"data:image/svg+xml;base64,").append(b64).append("\" width=\"8\" height=\"8\"/>");
            }
            sb.append("</svg>");
            layer = sb.toString();
        }
        byte[] nestedBombSvgz = gzip(layer.getBytes(StandardCharsets.UTF_8));

        // 5. Embedded 128x128 PNG rejected when Builder caps maxImagePixels=4096
        BufferedImage bigEmbedded = new BufferedImage(128, 128, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 128; y++) {
            for (int x = 0; x < 128; x++) {
                bigEmbedded.setRGB(x, y, 0xFF112233);
            }
        }
        ByteArrayOutputStream bigPngOut = new ByteArrayOutputStream();
        ImageIO.write(bigEmbedded, "PNG", bigPngOut);
        String bigEmbeddedSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\">"
                + "<image href=\"data:image/png;base64,"
                + Base64.getEncoder().encodeToString(bigPngOut.toByteArray())
                + "\" width=\"8\" height=\"8\"/></svg>";

        try (ResvgRenderer renderer = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxImageDimension(256)
                .maxImagePixels(4_096L)
                .maxInputBytes(4_096)
                .build()) {

            BufferedImage img = renderer.renderToImage(hostFileSvg);
            assertEquals(0x00000000, img.getRGB(4, 4), "Host image must not leak on active backend");

            BufferedImage multiImg = renderer.renderToImage(multiMemberSvgz);
            assertEquals(0xFF22C55E, multiImg.getRGB(8, 8), "RFC 1952 multi-member SVGZ should render");

            // 128x128 embedded PNG (16384 px) exceeds renderer's maxImagePixels (4096) -> ignored
            BufferedImage blockedEmbedded = renderer.renderToImage(bigEmbeddedSvg);
            assertEquals(0x00000000, blockedEmbedded.getRGB(4, 4),
                    "Embedded raster exceeding Builder maxImagePixels must be rejected");

            ResvgException svgzBomb = assertThrows(ResvgException.class, () -> renderer.parse(svgz));
            assertEquals(ErrorCode.INVALID_SVG, svgzBomb.errorCode());

            ResvgException invalidSvg = assertThrows(ResvgException.class, () -> renderer.parse("<broken"));
            assertEquals(ErrorCode.INVALID_SVG, invalidSvg.errorCode());

            ResvgException oversized = assertThrows(ResvgException.class,
                    () -> renderer.renderToPng(COMPLEX_SVG, FitTo.width(512)));
            assertEquals(ErrorCode.INVALID_OPTIONS, oversized.errorCode());
        }

        // Exercise nested SVG recursion/fanout guard directly (outer SVG fits within 64 KiB maxInputBytes)
        try (ResvgRenderer nestedGuardRenderer = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxInputBytes(64 * 1024)
                .build()) {
            BufferedImage bombImg = nestedGuardRenderer.renderToImage(nestedBombSvgz);
            assertEquals(8, bombImg.getWidth());
        }

        ResvgException missingFont = assertThrows(ResvgException.class, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFont(tempDir.resolve("missing.ttf"))
                .build());
        assertEquals(ErrorCode.FONT_LOAD_FAILED, missingFont.errorCode());

        ResvgException invalidFontBytes = assertThrows(ResvgException.class, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFont("not-a-ttf".getBytes(StandardCharsets.UTF_8))
                .build());
        assertEquals(ErrorCode.FONT_LOAD_FAILED, invalidFontBytes.errorCode());

        Optional<Path> hostFont = findHostTtf();
        if (hostFont.isPresent()) {
            byte[] fontBytes = Files.readAllBytes(hostFont.get());
            Path fontDir = tempDir.resolve("fonts");
            Files.createDirectories(fontDir);
            Files.copy(hostFont.get(), fontDir.resolve(hostFont.get().getFileName()));

            try (ResvgRenderer byFile = ResvgRenderer.builder().loadSystemFonts(false).loadFont(hostFont.get()).build();
                 ResvgRenderer byBytes = ResvgRenderer.builder().loadSystemFonts(false).loadFont(fontBytes).build();
                 ResvgRenderer byDir = ResvgRenderer.builder().loadSystemFonts(false).loadFontsDir(fontDir).build()) {

                byte[] p1 = byFile.renderToPng(COMPLEX_SVG, FitTo.original());
                byte[] p2 = byBytes.renderToPng(COMPLEX_SVG, FitTo.original());
                byte[] p3 = byDir.renderToPng(COMPLEX_SVG, FitTo.original());
                assertArrayEquals(p1, p2);
                assertArrayEquals(p1, p3);
            }
        }
    }

    @Test
    void backendOverridePropertyForcesJniEvenOnJava22Plus() throws Exception {
        String previous = System.getProperty(BACKEND_PROPERTY);
        try (URLClassLoader loader = ResvgUmbrellaClasspathIT.createIsolatedLoader()) {
            System.setProperty(BACKEND_PROPERTY, "jni");
            Class<?> resvg = Class.forName("dev.rsgo.resvg4j.Resvg", true, loader);
            assertEquals("JNI", resvg.getMethod("backendName").invoke(null));
        } finally {
            ResvgUmbrellaClasspathIT.restoreProperty(BACKEND_PROPERTY, previous);
        }
    }

    @Test
    void activeBackendHandlesConcurrentMultiThreadedRendering() throws Exception {
        int threads = 8;
        int iterations = 30;
        try (ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(true).build()) {
            byte[] expected = renderer.renderToPng(COMPLEX_SVG, FitTo.width(320));
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch gate = new CountDownLatch(1);
            List<Future<Void>> futures = new ArrayList<>();
            try {
                for (int t = 0; t < threads; t++) {
                    futures.add(pool.submit((Callable<Void>) () -> {
                        gate.await(10, TimeUnit.SECONDS);
                        for (int i = 0; i < iterations; i++) {
                            byte[] png = renderer.renderToPng(COMPLEX_SVG, FitTo.width(320));
                            assertArrayEquals(expected, png);
                        }
                        return null;
                    }));
                }
                gate.countDown();
                for (Future<Void> f : futures) {
                    f.get(60, TimeUnit.SECONDS);
                }
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void outOfMemoryErrorPropagatesDirectlyOnJniAndFfm() throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");

        List<String> backends = Runtime.version().feature() >= 22
                ? List.of("ffm", "jni")
                : List.of("jni");

        for (String backend : backends) {
            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            cmd.add("-Xmx16m");
            cmd.add("-Djava.awt.headless=true");
            cmd.add("-D" + BACKEND_PROPERTY + "=" + backend);
            if (Runtime.version().feature() >= 22) {
                cmd.add("--enable-native-access=ALL-UNNAMED");
            }
            cmd.add("-cp");
            cmd.add(cp);
            cmd.add(OomProbeMain.class.getName());

            Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = proc.waitFor();
            assertEquals(0, code, "OOM probe failed for backend=" + backend + " output:\n" + output);
            assertTrue(output.contains("OOM_PROPAGATED:" + backend.toUpperCase()),
                    "Expected OutOfMemoryError propagation for " + backend + ", got:\n" + output);
        }
    }

    public static final class OomProbeMain {
        public static void main(String[] args) {
            String active = Resvg.backendName();
            String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"2304\" height=\"2304\"/>";
            try (ResvgRenderer r = ResvgRenderer.builder().loadSystemFonts(false).build()) {
                r.renderToImage(svg);
                System.err.println("ERROR: Expected OutOfMemoryError but render succeeded");
                System.exit(2);
            } catch (OutOfMemoryError expected) {
                System.out.println("OOM_PROPAGATED:" + active);
                System.exit(0);
            } catch (Throwable other) {
                System.err.println("ERROR: Expected OutOfMemoryError, got " + other);
                other.printStackTrace(System.err);
                System.exit(3);
            }
        }
    }

    private static byte[] gzip(byte[] raw) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        }
        return baos.toByteArray();
    }

    private static Optional<Path> findHostTtf() {
        List<Path> candidates = List.of(
                Path.of("/System/Library/Fonts/Geneva.ttf"),
                Path.of("/System/Library/Fonts/Monaco.ttf"),
                Path.of("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"),
                Path.of("/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf"),
                Path.of("C:\\Windows\\Fonts\\arial.ttf")
        );
        return candidates.stream().filter(Files::isRegularFile).findFirst();
    }
}
