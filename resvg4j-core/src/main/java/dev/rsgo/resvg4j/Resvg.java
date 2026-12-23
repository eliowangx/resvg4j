package dev.rsgo.resvg4j;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One-line static entry points for rendering SVG to PNG bytes, PNG files, or {@link BufferedImage}.
 *
 * <p>Internally delegates to a lazily initialized, thread-safe cached {@link ResvgRenderer}
 * (with system fonts scanned once and cached) to avoid repeating expensive font discovery on
 * every call. In hot-redeployable application containers (such as Servlet/OSGi/plugin class loaders),
 * invoke {@link #closeDefaultRenderer()} on shutdown to release the cached native font database and
 * allow class loader unloading, or manage a dedicated {@link ResvgRenderer} directly.</p>
 *
 * <pre>{@code
 * byte[] png = Resvg.renderToPng(svgBytes, FitTo.width(1200));
 * BufferedImage img = Resvg.renderToImage(svgString, FitTo.scale(2.0f));
 * }</pre>
 */
public final class Resvg {

    private static final ReentrantReadWriteLock DEFAULT_LOCK = new ReentrantReadWriteLock();
    private static volatile ResvgRenderer defaultRenderer;

    private Resvg() {
    }

    /**
     * Returns the name of the active native backend: {@code "FFM"} on Java 22+ via Multi-Release JAR
     * (unless overridden or fallen back), or {@code "JNI"} on Java 17–21.
     *
     * @return backend identifier string ({@code "FFM"} or {@code "JNI"})
     * @throws ResvgException with {@link ResvgException.ErrorCode#NATIVE_LOAD_FAILED} if the native library cannot be loaded
     */
    public static String backendName() {
        return NativeBridgeProvider.get().backendName();
    }

    /**
     * Closes and releases the lazily cached default {@link ResvgRenderer} used by static {@code Resvg.renderTo*}
     * methods, freeing its native font database and unregistering its cleaner hook.
     *
     * <p>This method is thread-safe and idempotent. Any subsequent call to a static {@code Resvg.renderTo*}
     * method will lazily initialize a fresh default renderer.</p>
     */
    public static void closeDefaultRenderer() {
        DEFAULT_LOCK.writeLock().lock();
        try {
            ResvgRenderer existing = defaultRenderer;
            defaultRenderer = null;
            if (existing != null) {
                existing.close();
            }
        } finally {
            DEFAULT_LOCK.writeLock().unlock();
        }
    }

    /**
     * Renders raw SVG bytes to PNG bytes at the document's original intrinsic size.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @return encoded PNG bytes
     * @throws ResvgException if parsing or rendering fails
     */
    public static byte[] renderToPng(byte[] svgBytes) {
        return withDefaultRenderer(r -> r.renderToPng(svgBytes));
    }

    /**
     * Renders raw SVG bytes to PNG bytes using the specified {@link FitTo} sizing strategy.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @param fitTo    target sizing strategy (must not be {@code null})
     * @return encoded PNG bytes
     * @throws NullPointerException if {@code fitTo} is {@code null}
     * @throws ResvgException       if parsing, sizing validation, or rendering fails
     */
    public static byte[] renderToPng(byte[] svgBytes, FitTo fitTo) {
        return withDefaultRenderer(r -> r.renderToPng(svgBytes, fitTo));
    }

    /**
     * Renders a UTF-8 SVG string to PNG bytes at the document's original intrinsic size.
     *
     * @param svg SVG XML string
     * @return encoded PNG bytes
     * @throws ResvgException if parsing or rendering fails
     */
    public static byte[] renderToPng(String svg) {
        return withDefaultRenderer(r -> r.renderToPng(svg));
    }

    /**
     * Renders a UTF-8 SVG string to PNG bytes using the specified {@link FitTo} sizing strategy.
     *
     * @param svg   SVG XML string
     * @param fitTo target sizing strategy (must not be {@code null})
     * @return encoded PNG bytes
     * @throws NullPointerException if {@code fitTo} is {@code null}
     * @throws ResvgException       if parsing, sizing validation, or rendering fails
     */
    public static byte[] renderToPng(String svg, FitTo fitTo) {
        return withDefaultRenderer(r -> r.renderToPng(svg, fitTo));
    }

    /**
     * Renders raw SVG bytes to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha at the document's original intrinsic size.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @return rasterized {@link BufferedImage}
     * @throws ResvgException if parsing or rendering fails
     */
    public static BufferedImage renderToImage(byte[] svgBytes) {
        return withDefaultRenderer(r -> r.renderToImage(svgBytes));
    }

    /**
     * Renders raw SVG bytes to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha using the specified {@link FitTo} sizing strategy.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @param fitTo    target sizing strategy (must not be {@code null})
     * @return rasterized {@link BufferedImage}
     * @throws NullPointerException if {@code fitTo} is {@code null}
     * @throws ResvgException       if parsing, sizing validation, or rendering fails
     */
    public static BufferedImage renderToImage(byte[] svgBytes, FitTo fitTo) {
        return withDefaultRenderer(r -> r.renderToImage(svgBytes, fitTo));
    }

    /**
     * Renders a UTF-8 SVG string to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha at the document's original intrinsic size.
     *
     * @param svg SVG XML string
     * @return rasterized {@link BufferedImage}
     * @throws ResvgException if parsing or rendering fails
     */
    public static BufferedImage renderToImage(String svg) {
        return withDefaultRenderer(r -> r.renderToImage(svg));
    }

    /**
     * Renders a UTF-8 SVG string to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha using the specified {@link FitTo} sizing mode.
     *
     * @param svg   SVG XML string
     * @param fitTo target sizing strategy (must not be {@code null})
     * @return rasterized {@link BufferedImage}
     * @throws NullPointerException if {@code fitTo} is {@code null}
     * @throws ResvgException       if parsing, sizing validation, or rendering fails
     */
    public static BufferedImage renderToImage(String svg, FitTo fitTo) {
        return withDefaultRenderer(r -> r.renderToImage(svg, fitTo));
    }

    /**
     * Renders raw SVG bytes directly to a PNG file at the document's original intrinsic size.
     *
     * @param svgBytes   raw SVG or SVGZ bytes
     * @param outputPath destination PNG file path (must not be {@code null})
     * @throws IOException          if writing the output file fails
     * @throws NullPointerException if {@code outputPath} is {@code null}
     * @throws ResvgException       if parsing or rendering fails
     */
    public static void renderToPngFile(byte[] svgBytes, Path outputPath) throws IOException {
        withDefaultRendererIo(r -> r.renderToPngFile(svgBytes, outputPath));
    }

    /**
     * Renders raw SVG bytes directly to a PNG file using the specified {@link FitTo} sizing strategy.
     *
     * @param svgBytes   raw SVG or SVGZ bytes
     * @param outputPath destination PNG file path (must not be {@code null})
     * @param fitTo      target sizing strategy (must not be {@code null})
     * @throws IOException          if writing the output file fails
     * @throws NullPointerException if {@code outputPath} or {@code fitTo} is {@code null}
     * @throws ResvgException       if parsing, sizing validation, or rendering fails
     */
    public static void renderToPngFile(byte[] svgBytes, Path outputPath, FitTo fitTo) throws IOException {
        withDefaultRendererIo(r -> r.renderToPngFile(svgBytes, outputPath, fitTo));
    }

    /**
     * Renders a UTF-8 SVG string directly to a PNG file at the document's original intrinsic size.
     *
     * @param svg        SVG XML string
     * @param outputPath destination PNG file path (must not be {@code null})
     * @throws IOException          if writing the output file fails
     * @throws NullPointerException if {@code outputPath} is {@code null}
     * @throws ResvgException       if parsing or rendering fails
     */
    public static void renderToPngFile(String svg, Path outputPath) throws IOException {
        withDefaultRendererIo(r -> r.renderToPngFile(svg, outputPath));
    }

    /**
     * Renders a UTF-8 SVG string directly to a PNG file using the specified {@link FitTo} sizing strategy.
     *
     * @param svg        SVG XML string
     * @param outputPath destination PNG file path (must not be {@code null})
     * @param fitTo      target sizing strategy (must not be {@code null})
     * @throws IOException          if writing the output file fails
     * @throws NullPointerException if {@code outputPath} or {@code fitTo} is {@code null}
     * @throws ResvgException       if parsing, sizing validation, or rendering fails
     */
    public static void renderToPngFile(String svg, Path outputPath, FitTo fitTo) throws IOException {
        withDefaultRendererIo(r -> r.renderToPngFile(svg, outputPath, fitTo));
    }

    @FunctionalInterface
    private interface RendererAction<T> {
        T apply(ResvgRenderer renderer);
    }

    @FunctionalInterface
    private interface RendererIoAction {
        void run(ResvgRenderer renderer) throws IOException;
    }

    private static <T> T withDefaultRenderer(RendererAction<T> action) {
        ResvgRenderer r = lockReadAndGetOrCreate();
        try {
            return action.apply(r);
        } finally {
            DEFAULT_LOCK.readLock().unlock();
        }
    }

    private static void withDefaultRendererIo(RendererIoAction action) throws IOException {
        ResvgRenderer r = lockReadAndGetOrCreate();
        try {
            action.run(r);
        } finally {
            DEFAULT_LOCK.readLock().unlock();
        }
    }

    /**
     * Acquires the read lock with an initialized default renderer. On cache miss, upgrades via
     * write lock (caching only on success) and downgrades to the read lock before returning.
     * If initialization throws, no lock remains held by the caller.
     */
    private static ResvgRenderer lockReadAndGetOrCreate() {
        DEFAULT_LOCK.readLock().lock();
        ResvgRenderer r = defaultRenderer;
        if (r != null) {
            return r;
        }
        DEFAULT_LOCK.readLock().unlock();

        DEFAULT_LOCK.writeLock().lock();
        try {
            r = defaultRenderer;
            if (r == null) {
                r = ResvgRenderer.builder()
                        .loadSystemFonts(true)
                        .build();
                defaultRenderer = r;
            }
            DEFAULT_LOCK.readLock().lock();
            return r;
        } finally {
            DEFAULT_LOCK.writeLock().unlock();
        }
    }
}
