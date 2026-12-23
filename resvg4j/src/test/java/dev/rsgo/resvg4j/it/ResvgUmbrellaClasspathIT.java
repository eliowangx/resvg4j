package dev.rsgo.resvg4j.it;

import dev.rsgo.resvg4j.FitTo;
import dev.rsgo.resvg4j.Resvg;
import dev.rsgo.resvg4j.ResvgException.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * External-package integration tests verifying zero-configuration usage of the packaged, sealed
 * umbrella {@code dev.rsgo:resvg4j} and Multi-Release {@code resvg4j-core} JARs:
 * <ul>
 *   <li>Sealed {@code dev.rsgo.resvg4j} package and Multi-Release JAR backend routing</li>
 *   <li>Tamper detection &amp; re-extraction on same-length 1-byte corruption</li>
 *   <li>LIFO {@code deleteOnExit} cleanup removing both library file and parent temp dir</li>
 *   <li>Retryable native initialization without ExceptionInInitializerError poisoning</li>
 *   <li>Independent ClassLoader JNI loading without path collisions</li>
 *   <li>ClassLoader unloadability after {@link Resvg#closeDefaultRenderer()}</li>
 * </ul>
 */
class ResvgUmbrellaClasspathIT {

    private static final String NATIVE_PATH_PROPERTY = "resvg4j.native.path";
    private static final String NATIVE_TEMP_DIR_PROPERTY = "resvg4j.native.tempDir";
    private static final String BACKEND_PROPERTY = "resvg4j.backend";

    private static final String SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="120" height="60">
              <rect x="0" y="0" width="60" height="60" fill="#1d4ed8"/>
              <rect x="60" y="0" width="60" height="60" fill="#10b981"/>
            </svg>
            """;

    @Test
    void autoExtractsNativeLibraryFromSealedMrJarAndRoutesBackend() {
        String override = System.getProperty(NATIVE_PATH_PROPERTY);
        assertTrue(override == null || override.isBlank(),
                "Expected no -Dresvg4j.native.path override in umbrella IT, got: " + override);

        assertTrue(Resvg.class.getPackage().isSealed(),
                "Expected dev.rsgo.resvg4j package to be sealed in resvg4j-core JAR");

        String expectedBackend = Runtime.version().feature() >= 22 ? "FFM" : "JNI";
        assertEquals(expectedBackend, Resvg.backendName(),
                "Multi-Release JAR should route to " + expectedBackend + " on Java " + Runtime.version().feature());

        byte[] png = Resvg.renderToPng(SVG, FitTo.width(240));
        assertNotNull(png);
        assertTrue(png.length > 64);
        assertEquals((byte) 0x89, png[0]);
        assertEquals((byte) 'P', png[1]);
        assertEquals((byte) 'N', png[2]);
        assertEquals((byte) 'G', png[3]);

        BufferedImage img = Resvg.renderToImage(SVG, FitTo.original());
        assertEquals(120, img.getWidth());
        assertEquals(60, img.getHeight());
        assertEquals(0xFF1D4ED8, img.getRGB(30, 30));
        assertEquals(0xFF10B981, img.getRGB(90, 30));
    }

    @Test
    void detectsSameLengthTamperingInTempDirAndReExtractsCleanCopy(@TempDir Path tempDir) throws Exception {
        String prevTemp = System.getProperty(NATIVE_TEMP_DIR_PROPERTY);
        try (URLClassLoader loader = createIsolatedLoader()) {
            System.setProperty(NATIVE_TEMP_DIR_PROPERTY, tempDir.toString());

            Class<?> loaderCls = Class.forName("dev.rsgo.resvg4j.NativeLoader", true, loader);
            Method resolveMethod = loaderCls.getDeclaredMethod("resolveLibraryPath");
            resolveMethod.setAccessible(true);

            Path firstPath = (Path) resolveMethod.invoke(null);
            assertNotNull(firstPath);
            byte[] validBytes = Files.readAllBytes(firstPath);

            byte[] corrupted = validBytes.clone();
            corrupted[0] ^= 0xFF;
            Files.write(firstPath, corrupted);
            assertEquals(validBytes.length, Files.size(firstPath));

            Path secondPath = (Path) resolveMethod.invoke(null);
            assertNotNull(secondPath);
            assertNotEquals(firstPath, secondPath, "Tampered file must never be reused");
            assertArrayEquals(validBytes, Files.readAllBytes(secondPath),
                    "Re-extracted library must match original classpath resource bytes");
        } finally {
            restoreProperty(NATIVE_TEMP_DIR_PROPERTY, prevTemp);
        }
    }

    @Test
    void deleteOnExitCleansUpBothNativeLibraryAndParentTempDirectory(@TempDir Path tempDir) throws Exception {
        // On Windows, a loaded DLL remains file-locked by the OS until after process exit hooks finish.
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return;
        }

        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("java.class.path");

        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-Djava.awt.headless=true");
        cmd.add("-D" + NATIVE_TEMP_DIR_PROPERTY + "=" + tempDir.toAbsolutePath());
        if (Runtime.version().feature() >= 22) {
            cmd.add("--enable-native-access=ALL-UNNAMED");
        }
        cmd.add("-cp");
        cmd.add(cp);
        cmd.add(CleanExitProbeMain.class.getName());

        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        String output = new String(proc.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int exitCode = proc.waitFor();
        assertEquals(0, exitCode, "Clean exit probe failed:\n" + output);
        assertTrue(output.contains("RENDER_OK"), "Expected RENDER_OK marker:\n" + output);

        try (Stream<Path> leftover = Files.list(tempDir)) {
            List<Path> entries = leftover.toList();
            assertTrue(entries.isEmpty(),
                    "Expected deleteOnExit (LIFO) to delete both library and resvg4j-native-* parent dir, found: " + entries);
        }
    }

    @Test
    void failedExtractionThrowsResvgExceptionAndAllowsRetryInSameClassLoader(@TempDir Path tempDir) throws Exception {
        if (System.getProperty("os.name", "").toLowerCase().contains("win")) {
            return;
        }

        Path readOnlyDir = tempDir.resolve("readonly-tmp");
        Path writableDir = tempDir.resolve("writable-tmp");
        Files.createDirectories(readOnlyDir);
        Files.createDirectories(writableDir);
        Files.setPosixFilePermissions(readOnlyDir, PosixFilePermissions.fromString("r-xr-xr-x"));

        String prevTemp = System.getProperty(NATIVE_TEMP_DIR_PROPERTY);
        try (URLClassLoader loader = createIsolatedLoader()) {
            System.setProperty(NATIVE_TEMP_DIR_PROPERTY, readOnlyDir.toString());

            Class<?> resvgCls = Class.forName("dev.rsgo.resvg4j.Resvg", true, loader);
            Method backendName = resvgCls.getMethod("backendName");
            Method renderToPng = resvgCls.getMethod("renderToPng", String.class);
            Method closeDefault = resvgCls.getMethod("closeDefaultRenderer");

            InvocationTargetException ex1 = assertThrows(InvocationTargetException.class,
                    () -> backendName.invoke(null));
            assertEquals("dev.rsgo.resvg4j.ResvgException", ex1.getCause().getClass().getName());
            Object code1 = ex1.getCause().getClass().getMethod("errorCode").invoke(ex1.getCause());
            assertEquals(ErrorCode.NATIVE_LOAD_FAILED.name(), code1.toString());

            InvocationTargetException ex2 = assertThrows(InvocationTargetException.class,
                    () -> renderToPng.invoke(null, SVG));
            assertEquals("dev.rsgo.resvg4j.ResvgException", ex2.getCause().getClass().getName());

            System.setProperty(NATIVE_TEMP_DIR_PROPERTY, writableDir.toString());
            String activeBackend = (String) backendName.invoke(null);
            assertNotNull(activeBackend);
            byte[] png = (byte[]) renderToPng.invoke(null, SVG);
            assertTrue(png.length > 64);
            closeDefault.invoke(null);
        } finally {
            restoreProperty(NATIVE_TEMP_DIR_PROPERTY, prevTemp);
            Files.setPosixFilePermissions(readOnlyDir, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void twoIndependentClassLoadersBothLoadAndRenderUnderJni() throws Exception {
        String prevBackend = System.getProperty(BACKEND_PROPERTY);
        try {
            System.setProperty(BACKEND_PROPERTY, "jni");
            try (URLClassLoader cl1 = createIsolatedLoader();
                 URLClassLoader cl2 = createIsolatedLoader()) {

                Class<?> resvg1 = Class.forName("dev.rsgo.resvg4j.Resvg", true, cl1);
                Class<?> resvg2 = Class.forName("dev.rsgo.resvg4j.Resvg", true, cl2);

                assertEquals("JNI", resvg1.getMethod("backendName").invoke(null));
                assertEquals("JNI", resvg2.getMethod("backendName").invoke(null));

                byte[] png1 = (byte[]) resvg1.getMethod("renderToPng", String.class).invoke(null, SVG);
                byte[] png2 = (byte[]) resvg2.getMethod("renderToPng", String.class).invoke(null, SVG);
                assertArrayEquals(png1, png2);

                resvg1.getMethod("closeDefaultRenderer").invoke(null);
                resvg2.getMethod("closeDefaultRenderer").invoke(null);
            }
        } finally {
            restoreProperty(BACKEND_PROPERTY, prevBackend);
        }
    }

    @Test
    void isolatedClassLoaderIsCollectibleAfterCloseDefaultRenderer() throws Exception {
        WeakReference<ClassLoader> weakRef = loadRenderAndCloseInIsolatedLoader();

        for (int i = 0; i < 30 && weakRef.get() != null; i++) {
            System.gc();
            Thread.sleep(50);
        }
        assertNull(weakRef.get(),
                "Isolated ClassLoader should be garbage collected after Resvg.closeDefaultRenderer()");
    }

    public static final class CleanExitProbeMain {
        public static void main(String[] args) {
            byte[] png = Resvg.renderToPng(SVG);
            if (png.length <= 64) {
                System.exit(2);
            }
            Resvg.closeDefaultRenderer();
            System.out.println("RENDER_OK:" + Resvg.backendName());
        }
    }

    private static WeakReference<ClassLoader> loadRenderAndCloseInIsolatedLoader() throws Exception {
        URLClassLoader cl = createIsolatedLoader();
        WeakReference<ClassLoader> ref = new WeakReference<>(cl);
        try {
            Class<?> resvg = Class.forName("dev.rsgo.resvg4j.Resvg", true, cl);
            byte[] png = (byte[]) resvg.getMethod("renderToPng", String.class).invoke(null, SVG);
            assertTrue(png.length > 64);
            resvg.getMethod("closeDefaultRenderer").invoke(null);
        } finally {
            cl.close();
        }
        return ref;
    }

    static URLClassLoader createIsolatedLoader() throws Exception {
        String cp = System.getProperty("java.class.path");
        List<URL> urls = new ArrayList<>();
        for (String entry : cp.split(File.pathSeparator)) {
            if (!entry.isBlank()) {
                urls.add(Path.of(entry).toUri().toURL());
            }
        }
        return new URLClassLoader(urls.toArray(URL[]::new), ClassLoader.getPlatformClassLoader());
    }

    static void restoreProperty(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
