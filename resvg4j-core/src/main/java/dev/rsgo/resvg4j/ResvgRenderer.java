package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Reusable, immutable, thread-safe SVG renderer with a preloaded font database and configuration.
 *
 * <p>Recommended for web services, batch jobs, and Docker environments: build one instance via
 * {@link #builder()} at startup (loading custom fonts once) and share it safely across threads.</p>
 *
 * <p><strong>Security defaults:</strong> External local-file {@code <image href="...">} references
 * are disabled so untrusted SVGs cannot read host filesystem images. Raw SVG inputs, gzip-compressed
 * SVGZ payloads, embedded {@code data:} URI images, and raster output pixel budgets are all bounded
 * by default.</p>
 *
 * <pre>{@code
 * try (ResvgRenderer renderer = ResvgRenderer.builder()
 *         .loadSystemFonts(false)
 *         .loadFontsDir(Path.of("/app/fonts"))
 *         .backgroundColor(0xFFFFFFFF)
 *         .build()) {
 *     byte[] png = renderer.renderToPng(svgBytes, FitTo.width(1200));
 * }
 * }</pre>
 *
 * <p><strong>Thread safety:</strong> All parsing and rendering methods are safe to invoke concurrently
 * from multiple threads until {@link #close()} is called. Calling {@link #close()} multiple times is
 * safe and idempotent.</p>
 */
public final class ResvgRenderer implements AutoCloseable {

    /** Default target DPI ({@code 96.0f}) used for SVG unit conversion. */
    public static final float DEFAULT_DPI = 96.0f;

    /** Default maximum width or height in pixels ({@code 16384}). */
    public static final int DEFAULT_MAX_IMAGE_DIMENSION = 16_384;

    /** Default maximum total output pixels ({@code 67,108,864} pixels = 256 MiB RGBA). */
    public static final long DEFAULT_MAX_IMAGE_PIXELS = 67_108_864L;

    /** Hard upper bound on output pixels that can fit in a single Java {@code byte[]} RGBA buffer. */
    public static final long MAX_ALLOWED_IMAGE_PIXELS = (Integer.MAX_VALUE - 8L) / 4L;

    /** Default maximum raw or decompressed SVG/SVGZ input size in bytes (32 MiB). */
    public static final int DEFAULT_MAX_INPUT_BYTES = 32 * 1024 * 1024;

    private final NativeBridge bridge;
    private final AtomicLong optionsHandle;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Cleaner.Cleanable cleanable;
    private final int backgroundColor;
    private final int maxImageDimension;
    private final long maxImagePixels;

    /**
     * Shares {@code lock} with its owning {@link ResvgRenderer} (without retaining a back-reference
     * to the renderer) so both explicit {@link #close()} and GC-driven {@link Cleaner} reclamation
     * acquire the write lock before freeing the native options handle.
     */
    private static final class NativeState implements Runnable {
        private final NativeBridge bridge;
        private final AtomicLong handle;
        private final ReentrantReadWriteLock lock;

        NativeState(NativeBridge bridge, AtomicLong handle, ReentrantReadWriteLock lock) {
            this.bridge = bridge;
            this.handle = handle;
            this.lock = lock;
        }

        @Override
        public void run() {
            lock.writeLock().lock();
            try {
                long h = handle.getAndSet(0L);
                if (h != 0L) {
                    bridge.destroyOptions(h);
                }
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    ResvgRenderer(
            NativeBridge bridge,
            long optionsHandle,
            int backgroundColor,
            int maxImageDimension,
            long maxImagePixels
    ) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.optionsHandle = new AtomicLong(optionsHandle);
        this.backgroundColor = backgroundColor;
        this.maxImageDimension = maxImageDimension;
        this.maxImagePixels = maxImagePixels;
        this.cleanable = ResvgCleaner.INSTANCE.register(this, new NativeState(bridge, this.optionsHandle, this.lock));
    }

    /**
     * Creates a new {@link Builder} for configuring a {@link ResvgRenderer}.
     *
     * @return new builder instance with default settings
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * Parses raw SVG bytes (UTF-8 XML or gzip-compressed SVGZ) into a reusable {@link ResvgDocument}.
     *
     * @param svgBytes raw SVG or SVGZ payload (must not be {@code null} or empty)
     * @return parsed {@link ResvgDocument} that should be closed via {@code try-with-resources}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        with {@link ErrorCode#INVALID_SVG} if parsing or size validation fails
     */
    public ResvgDocument parse(byte[] svgBytes) {
        if (svgBytes == null || svgBytes.length == 0) {
            throw new ResvgException(ErrorCode.INVALID_SVG, "SVG data must not be null or empty");
        }
        lock.readLock().lock();
        try {
            long docHandle = bridge.parseSvg(requireHandle(), svgBytes);
            try {
                return new ResvgDocument(bridge, docHandle, backgroundColor, maxImageDimension, maxImagePixels);
            } catch (Throwable t) {
                try {
                    bridge.destroyDocument(docHandle);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
                throw t;
            }
        } finally {
            lock.readLock().unlock();
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Parses a UTF-8 SVG string into a reusable {@link ResvgDocument}.
     *
     * @param svg SVG XML content (must not be {@code null} or empty)
     * @return parsed {@link ResvgDocument} that should be closed via {@code try-with-resources}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        with {@link ErrorCode#INVALID_SVG} if parsing or size validation fails
     */
    public ResvgDocument parse(String svg) {
        if (svg == null || svg.isEmpty()) {
            throw new ResvgException(ErrorCode.INVALID_SVG, "SVG string must not be null or empty");
        }
        return parse(svg.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Parses and renders raw SVG bytes to PNG bytes at the document's original size.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @return encoded PNG bytes
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing or rendering fails
     */
    public byte[] renderToPng(byte[] svgBytes) {
        return renderToPng(svgBytes, FitTo.original());
    }

    /**
     * Parses and renders raw SVG bytes to PNG bytes using the given {@link FitTo} sizing mode.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @param fitTo    target sizing strategy (must not be {@code null})
     * @return encoded PNG bytes
     * @throws NullPointerException  if {@code fitTo} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing, dimension validation, or rendering fails
     */
    public byte[] renderToPng(byte[] svgBytes, FitTo fitTo) {
        Objects.requireNonNull(fitTo, "fitTo");
        try (ResvgDocument doc = parse(svgBytes)) {
            return doc.renderToPng(fitTo);
        }
    }

    /**
     * Parses and renders an SVG string to PNG bytes at the document's original size.
     *
     * @param svg SVG XML string
     * @return encoded PNG bytes
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing or rendering fails
     */
    public byte[] renderToPng(String svg) {
        return renderToPng(svg, FitTo.original());
    }

    /**
     * Parses and renders an SVG string to PNG bytes using the given {@link FitTo} sizing mode.
     *
     * @param svg   SVG XML string
     * @param fitTo target sizing strategy (must not be {@code null})
     * @return encoded PNG bytes
     * @throws NullPointerException  if {@code fitTo} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing, dimension validation, or rendering fails
     */
    public byte[] renderToPng(String svg, FitTo fitTo) {
        Objects.requireNonNull(fitTo, "fitTo");
        try (ResvgDocument doc = parse(svg)) {
            return doc.renderToPng(fitTo);
        }
    }

    /**
     * Parses and renders raw SVG bytes directly to a PNG file at the document's original size.
     *
     * @param svgBytes   raw SVG or SVGZ bytes
     * @param outputPath destination PNG file path (must not be {@code null})
     * @throws IOException           if writing the file fails
     * @throws NullPointerException  if {@code outputPath} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing or rendering fails
     */
    public void renderToPngFile(byte[] svgBytes, Path outputPath) throws IOException {
        renderToPngFile(svgBytes, outputPath, FitTo.original());
    }

    /**
     * Parses and renders raw SVG bytes directly to a PNG file using the given {@link FitTo} sizing mode.
     *
     * @param svgBytes   raw SVG or SVGZ bytes
     * @param outputPath destination PNG file path (must not be {@code null})
     * @param fitTo      target sizing strategy (must not be {@code null})
     * @throws IOException           if writing the file fails
     * @throws NullPointerException  if {@code outputPath} or {@code fitTo} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing, dimension validation, or rendering fails
     */
    public void renderToPngFile(byte[] svgBytes, Path outputPath, FitTo fitTo) throws IOException {
        Objects.requireNonNull(outputPath, "outputPath");
        Objects.requireNonNull(fitTo, "fitTo");
        try (ResvgDocument doc = parse(svgBytes)) {
            doc.renderToPngFile(outputPath, fitTo);
        }
    }

    /**
     * Parses and renders an SVG string directly to a PNG file at the document's original size.
     *
     * @param svg        SVG XML string
     * @param outputPath destination PNG file path (must not be {@code null})
     * @throws IOException           if writing the file fails
     * @throws NullPointerException  if {@code outputPath} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing or rendering fails
     */
    public void renderToPngFile(String svg, Path outputPath) throws IOException {
        renderToPngFile(svg, outputPath, FitTo.original());
    }

    /**
     * Parses and renders an SVG string directly to a PNG file using the given {@link FitTo} sizing mode.
     *
     * @param svg        SVG XML string
     * @param outputPath destination PNG file path (must not be {@code null})
     * @param fitTo      target sizing strategy (must not be {@code null})
     * @throws IOException           if writing the file fails
     * @throws NullPointerException  if {@code outputPath} or {@code fitTo} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing, dimension validation, or rendering fails
     */
    public void renderToPngFile(String svg, Path outputPath, FitTo fitTo) throws IOException {
        Objects.requireNonNull(outputPath, "outputPath");
        Objects.requireNonNull(fitTo, "fitTo");
        try (ResvgDocument doc = parse(svg)) {
            doc.renderToPngFile(outputPath, fitTo);
        }
    }

    /**
     * Parses and renders raw SVG bytes to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha at the document's original size.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @return rasterized {@link BufferedImage}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing or rendering fails
     */
    public BufferedImage renderToImage(byte[] svgBytes) {
        return renderToImage(svgBytes, FitTo.original());
    }

    /**
     * Parses and renders raw SVG bytes to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha using the given {@link FitTo} sizing mode.
     *
     * @param svgBytes raw SVG or SVGZ bytes
     * @param fitTo    target sizing strategy (must not be {@code null})
     * @return rasterized {@link BufferedImage}
     * @throws NullPointerException  if {@code fitTo} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing, dimension validation, or rendering fails
     */
    public BufferedImage renderToImage(byte[] svgBytes, FitTo fitTo) {
        Objects.requireNonNull(fitTo, "fitTo");
        try (ResvgDocument doc = parse(svgBytes)) {
            return doc.renderToImage(fitTo);
        }
    }

    /**
     * Parses and renders an SVG string to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha at the document's original size.
     *
     * @param svg SVG XML string
     * @return rasterized {@link BufferedImage}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing or rendering fails
     */
    public BufferedImage renderToImage(String svg) {
        return renderToImage(svg, FitTo.original());
    }

    /**
     * Parses and renders an SVG string to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha using the given {@link FitTo} sizing mode.
     *
     * @param svg   SVG XML string
     * @param fitTo target sizing strategy (must not be {@code null})
     * @return rasterized {@link BufferedImage}
     * @throws NullPointerException  if {@code fitTo} is {@code null}
     * @throws IllegalStateException if this renderer has already been closed
     * @throws ResvgException        if parsing, dimension validation, or rendering fails
     */
    public BufferedImage renderToImage(String svg, FitTo fitTo) {
        Objects.requireNonNull(fitTo, "fitTo");
        try (ResvgDocument doc = parse(svg)) {
            return doc.renderToImage(fitTo);
        }
    }

    /**
     * Returns {@code true} if this renderer has already been closed.
     *
     * @return {@code true} after {@link #close()} has released the native options handle
     */
    public boolean isClosed() {
        return optionsHandle.get() == 0L;
    }

    /**
     * Releases the underlying native options and font database.
     *
     * <p>This method is thread-safe and idempotent: subsequent calls have no effect.</p>
     */
    @Override
    public void close() {
        cleanable.clean();
    }

    private long requireHandle() {
        long h = optionsHandle.get();
        if (h == 0L) {
            throw new IllegalStateException("ResvgRenderer has already been closed");
        }
        return h;
    }

    /**
     * Fluent builder for {@link ResvgRenderer}.
     */
    public static final class Builder {

        private sealed interface FontSource permits FontFileSource, FontDirSource, FontBytesSource {
        }

        private record FontFileSource(Path path) implements FontSource {
        }

        private record FontDirSource(Path dir) implements FontSource {
        }

        private record FontBytesSource(byte[] data) implements FontSource {
        }

        private float dpi = DEFAULT_DPI;
        private String defaultFontFamily;
        private boolean loadSystemFonts = true;
        private int backgroundColor = 0;
        private int maxImageDimension = DEFAULT_MAX_IMAGE_DIMENSION;
        private long maxImagePixels = DEFAULT_MAX_IMAGE_PIXELS;
        private int maxInputBytes = DEFAULT_MAX_INPUT_BYTES;
        private final List<FontSource> fontSources = new ArrayList<>();

        private Builder() {
        }

        /**
         * Sets target DPI for unit conversion (default {@code 96f}). Must be finite and {@code > 0}.
         *
         * @param dpi dots per inch
         * @return this builder
         * @throws ResvgException with {@link ErrorCode#INVALID_OPTIONS} if {@code dpi} is not finite or {@code <= 0}
         */
        public Builder dpi(float dpi) {
            if (!Float.isFinite(dpi) || dpi <= 0.0f) {
                throw new ResvgException(
                        ErrorCode.INVALID_OPTIONS,
                        "dpi must be finite and > 0, got: " + dpi
                );
            }
            this.dpi = dpi;
            return this;
        }

        /**
         * Sets the default font family used when an SVG {@code <text>} element omits {@code font-family}.
         *
         * @param defaultFontFamily font family name (e.g. {@code "Noto Sans SC"}), or {@code null} for engine default
         * @return this builder
         */
        public Builder defaultFontFamily(String defaultFontFamily) {
            this.defaultFontFamily = defaultFontFamily;
            return this;
        }

        /**
         * Controls whether system fonts are scanned during {@link #build()} (default {@code true}).
         *
         * <p>Setting this to {@code false} speeds up initialization in minimal Docker containers
         * when custom fonts are supplied explicitly via {@link #loadFont(Path)}, {@link #loadFont(byte[])},
         * or {@link #loadFontsDir(Path)}.</p>
         *
         * @param loadSystemFonts {@code true} to scan host system font directories
         * @return this builder
         */
        public Builder loadSystemFonts(boolean loadSystemFonts) {
            this.loadSystemFonts = loadSystemFonts;
            return this;
        }

        /**
         * Queues a single font file (e.g. {@code .ttf}, {@code .otf}, {@code .ttc}) to be loaded during {@link #build()}.
         *
         * @param fontPath path to the font file (must not be {@code null})
         * @return this builder
         * @throws NullPointerException if {@code fontPath} is {@code null}
         */
        public Builder loadFont(Path fontPath) {
            Objects.requireNonNull(fontPath, "fontPath");
            fontSources.add(new FontFileSource(fontPath));
            return this;
        }

        /**
         * Queues all valid font files in the specified directory to be loaded during {@link #build()}.
         *
         * <p>An empty directory is accepted; if candidate font files are present but none can be parsed,
         * {@link #build()} throws {@link ResvgException} with {@link ErrorCode#FONT_LOAD_FAILED}.</p>
         *
         * @param fontsDir path to the fonts directory (must not be {@code null})
         * @return this builder
         * @throws NullPointerException if {@code fontsDir} is {@code null}
         */
        public Builder loadFontsDir(Path fontsDir) {
            Objects.requireNonNull(fontsDir, "fontsDir");
            fontSources.add(new FontDirSource(fontsDir));
            return this;
        }

        /**
         * Queues an in-memory font byte array (e.g. loaded from classpath resources) to be loaded during {@link #build()}.
         *
         * @param fontBytes raw font file bytes (must not be {@code null} or empty)
         * @return this builder
         * @throws ResvgException with {@link ErrorCode#FONT_LOAD_FAILED} if {@code fontBytes} is {@code null} or empty
         */
        public Builder loadFont(byte[] fontBytes) {
            if (fontBytes == null || fontBytes.length == 0) {
                throw new ResvgException(ErrorCode.FONT_LOAD_FAILED, "Font bytes must not be null or empty");
            }
            fontSources.add(new FontBytesSource(fontBytes.clone()));
            return this;
        }

        /**
         * Sets the canvas background color in {@code 0xAARRGGBB} format.
         * When alpha is {@code 0} (default), the background remains transparent.
         *
         * @param argb background color in {@code 0xAARRGGBB} format
         * @return this builder
         */
        public Builder backgroundColor(int argb) {
            this.backgroundColor = argb;
            return this;
        }

        /**
         * Sets the maximum allowed output width or height in pixels to prevent oversized rasters
         * (default {@value #DEFAULT_MAX_IMAGE_DIMENSION}).
         *
         * @param maxImageDimension maximum output dimension in pixels (must be {@code > 0})
         * @return this builder
         * @throws ResvgException with {@link ErrorCode#INVALID_OPTIONS} if {@code maxImageDimension <= 0}
         */
        public Builder maxImageDimension(int maxImageDimension) {
            if (maxImageDimension <= 0) {
                throw new ResvgException(
                        ErrorCode.INVALID_OPTIONS,
                        "maxImageDimension must be > 0, got: " + maxImageDimension
                );
            }
            this.maxImageDimension = maxImageDimension;
            return this;
        }

        /**
         * Sets the maximum allowed total output pixel count ({@code width * height}) per render
         * (default {@value #DEFAULT_MAX_IMAGE_PIXELS}, capped at {@value #MAX_ALLOWED_IMAGE_PIXELS}).
         *
         * @param maxImagePixels maximum total pixels (must be in {@code [1, MAX_ALLOWED_IMAGE_PIXELS]})
         * @return this builder
         * @throws ResvgException with {@link ErrorCode#INVALID_OPTIONS} if out of range
         */
        public Builder maxImagePixels(long maxImagePixels) {
            if (maxImagePixels <= 0L || maxImagePixels > MAX_ALLOWED_IMAGE_PIXELS) {
                throw new ResvgException(
                        ErrorCode.INVALID_OPTIONS,
                        "maxImagePixels must be in [1, " + MAX_ALLOWED_IMAGE_PIXELS + "], got: " + maxImagePixels
                );
            }
            this.maxImagePixels = maxImagePixels;
            return this;
        }

        /**
         * Sets the maximum allowed raw SVG input size, decompressed SVGZ payload size, and embedded
         * {@code data:} URI image size in bytes (default {@value #DEFAULT_MAX_INPUT_BYTES}).
         *
         * @param maxInputBytes maximum input size in bytes (must be {@code > 0})
         * @return this builder
         * @throws ResvgException with {@link ErrorCode#INVALID_OPTIONS} if {@code maxInputBytes <= 0}
         */
        public Builder maxInputBytes(int maxInputBytes) {
            if (maxInputBytes <= 0) {
                throw new ResvgException(
                        ErrorCode.INVALID_OPTIONS,
                        "maxInputBytes must be > 0, got: " + maxInputBytes
                );
            }
            this.maxInputBytes = maxInputBytes;
            return this;
        }

        /**
         * Builds an immutable, thread-safe {@link ResvgRenderer}.
         *
         * <p>If loading any configured font fails, the partially created native options handle is
         * immediately released before rethrowing.</p>
         *
         * @return configured {@link ResvgRenderer}
         * @throws ResvgException with {@link ErrorCode#FONT_LOAD_FAILED}, {@link ErrorCode#INVALID_OPTIONS},
         *                        or {@link ErrorCode#NATIVE_LOAD_FAILED} if initialization fails
         */
        public ResvgRenderer build() {
            NativeBridge bridge = NativeBridgeProvider.get();
            long optionsHandle = bridge.createOptions(
                    dpi,
                    defaultFontFamily,
                    loadSystemFonts,
                    maxInputBytes,
                    maxImageDimension,
                    maxImagePixels
            );
            try {
                for (FontSource source : fontSources) {
                    if (source instanceof FontFileSource fileSource) {
                        bridge.loadFontFile(optionsHandle, fileSource.path().toAbsolutePath().toString());
                    } else if (source instanceof FontDirSource dirSource) {
                        bridge.loadFontsDir(optionsHandle, dirSource.dir().toAbsolutePath().toString());
                    } else if (source instanceof FontBytesSource bytesSource) {
                        bridge.loadFontData(optionsHandle, bytesSource.data());
                    }
                }
                return new ResvgRenderer(bridge, optionsHandle, backgroundColor, maxImageDimension, maxImagePixels);
            } catch (Throwable t) {
                try {
                    bridge.destroyOptions(optionsHandle);
                } catch (Throwable suppressed) {
                    t.addSuppressed(suppressed);
                }
                throw t;
            }
        }
    }
}
