package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.IOException;
import java.lang.ref.Cleaner;
import java.lang.ref.Reference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * A parsed, immutable SVG document backed by a native {@code usvg::Tree}.
 *
 * <p>Parsing once via {@link ResvgRenderer#parse(byte[])} and calling {@link #renderToPng(FitTo)}
 * or {@link #renderToImage(FitTo)} multiple times avoids re-parsing XML/CSS and re-laying out text
 * when producing multiple output resolutions (such as thumbnails and Retina assets).</p>
 *
 * <p><strong>Thread safety:</strong> Instances are safe for concurrent reads and rendering across
 * multiple threads until {@link #close()} is called. Calling {@link #close()} multiple times is
 * thread-safe and idempotent. A {@link Cleaner} safety net also reclaims native memory on GC if
 * {@code close()} is omitted, though {@code try-with-resources} is strongly recommended.</p>
 */
public final class ResvgDocument implements AutoCloseable {

    private final NativeBridge bridge;
    private final AtomicLong handle;
    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final Cleaner.Cleanable cleanable;
    private final int backgroundColor;
    private final int maxImageDimension;
    private final long maxImagePixels;

    /**
     * Shares {@code lock} with its owning {@link ResvgDocument} (without retaining a back-reference
     * to the document) so both explicit {@link #close()} and GC-driven {@link Cleaner} reclamation
     * acquire the write lock before freeing the native handle.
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
                    bridge.destroyDocument(h);
                }
            } finally {
                lock.writeLock().unlock();
            }
        }
    }

    ResvgDocument(
            NativeBridge bridge,
            long nativeHandle,
            int backgroundColor,
            int maxImageDimension,
            long maxImagePixels
    ) {
        this.bridge = Objects.requireNonNull(bridge, "bridge");
        this.handle = new AtomicLong(nativeHandle);
        this.backgroundColor = backgroundColor;
        this.maxImageDimension = maxImageDimension;
        this.maxImagePixels = maxImagePixels;
        this.cleanable = ResvgCleaner.INSTANCE.register(this, new NativeState(bridge, this.handle, this.lock));
    }

    /**
     * Returns the intrinsic SVG width in user units (pixels at the renderer's configured DPI).
     *
     * @return positive finite document width
     * @throws IllegalStateException if this document has already been closed
     */
    public float width() {
        lock.readLock().lock();
        try {
            return bridge.getDocumentWidth(requireHandle());
        } finally {
            lock.readLock().unlock();
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Returns the intrinsic SVG height in user units (pixels at the renderer's configured DPI).
     *
     * @return positive finite document height
     * @throws IllegalStateException if this document has already been closed
     */
    public float height() {
        lock.readLock().lock();
        try {
            return bridge.getDocumentHeight(requireHandle());
        } finally {
            lock.readLock().unlock();
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Renders this document to PNG bytes at its original intrinsic size.
     *
     * @return encoded PNG image bytes
     * @throws IllegalStateException if this document has already been closed
     * @throws ResvgException        if output dimensions exceed configured limits or rendering fails
     */
    public byte[] renderToPng() {
        return renderToPng(FitTo.original());
    }

    /**
     * Renders this document to PNG bytes using the specified {@link FitTo} sizing mode.
     *
     * @param fitTo target sizing strategy (must not be {@code null})
     * @return encoded PNG image bytes
     * @throws NullPointerException  if {@code fitTo} is {@code null}
     * @throws IllegalStateException if this document has already been closed
     * @throws ResvgException        if output dimensions exceed configured limits or rendering fails
     */
    public byte[] renderToPng(FitTo fitTo) {
        Objects.requireNonNull(fitTo, "fitTo");
        int fitType = NativeBridge.fitType(fitTo);
        double fitValue = NativeBridge.fitValue(fitTo);
        lock.readLock().lock();
        try {
            return bridge.renderToPng(
                    requireHandle(),
                    fitType,
                    fitValue,
                    backgroundColor,
                    maxImageDimension,
                    maxImagePixels
            );
        } finally {
            lock.readLock().unlock();
            Reference.reachabilityFence(this);
        }
    }

    /**
     * Renders this document to a PNG file at its original intrinsic size, creating parent directories if needed.
     *
     * @param outputPath destination PNG file path (must not be {@code null})
     * @throws IOException           if writing the output file fails
     * @throws NullPointerException  if {@code outputPath} is {@code null}
     * @throws IllegalStateException if this document has already been closed
     * @throws ResvgException        if rendering fails
     */
    public void renderToPngFile(Path outputPath) throws IOException {
        renderToPngFile(outputPath, FitTo.original());
    }

    /**
     * Renders this document to a PNG file using the specified {@link FitTo} sizing mode,
     * creating parent directories if needed.
     *
     * @param outputPath destination PNG file path (must not be {@code null})
     * @param fitTo      target sizing strategy (must not be {@code null})
     * @throws IOException           if writing the output file fails
     * @throws NullPointerException  if {@code outputPath} or {@code fitTo} is {@code null}
     * @throws IllegalStateException if this document has already been closed
     * @throws ResvgException        if output dimensions exceed configured limits or rendering fails
     */
    public void renderToPngFile(Path outputPath, FitTo fitTo) throws IOException {
        Objects.requireNonNull(outputPath, "outputPath");
        byte[] png = renderToPng(fitTo);
        Path parent = outputPath.toAbsolutePath().getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Files.write(outputPath, png);
    }

    /**
     * Renders this document to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha at its original intrinsic size.
     *
     * @return rasterized {@link BufferedImage} in {@code TYPE_INT_ARGB} format
     * @throws IllegalStateException if this document has already been closed
     * @throws ResvgException        if output dimensions exceed configured limits or rendering fails
     */
    public BufferedImage renderToImage() {
        return renderToImage(FitTo.original());
    }

    /**
     * Renders this document to a {@link BufferedImage} ({@link BufferedImage#TYPE_INT_ARGB})
     * with straight (un-premultiplied) alpha using the specified {@link FitTo} sizing mode.
     *
     * @param fitTo target sizing strategy (must not be {@code null})
     * @return rasterized {@link BufferedImage} in {@code TYPE_INT_ARGB} format
     * @throws NullPointerException  if {@code fitTo} is {@code null}
     * @throws IllegalStateException if this document has already been closed
     * @throws ResvgException        if output dimensions exceed configured limits or rendering fails
     */
    public BufferedImage renderToImage(FitTo fitTo) {
        Objects.requireNonNull(fitTo, "fitTo");
        int fitType = NativeBridge.fitType(fitTo);
        double fitValue = NativeBridge.fitValue(fitTo);
        int[] dims = new int[2];
        byte[] rgba;
        lock.readLock().lock();
        try {
            rgba = bridge.renderToRgba(
                    requireHandle(),
                    fitType,
                    fitValue,
                    backgroundColor,
                    maxImageDimension,
                    maxImagePixels,
                    dims
            );
        } finally {
            lock.readLock().unlock();
            Reference.reachabilityFence(this);
        }

        int width = dims[0];
        int height = dims[1];
        long expectedBytes = 4L * width * height;
        if (width <= 0 || height <= 0 || rgba == null || expectedBytes != rgba.length) {
            throw new ResvgException(
                    ErrorCode.RENDER_FAILED,
                    "Native renderer returned inconsistent RGBA buffer for size " + width + "x" + height
            );
        }

        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        int[] pixels = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
        for (int i = 0, p = 0; i < pixels.length; i++, p += 4) {
            int r = rgba[p] & 0xFF;
            int g = rgba[p + 1] & 0xFF;
            int b = rgba[p + 2] & 0xFF;
            int a = rgba[p + 3] & 0xFF;
            pixels[i] = (a << 24) | (r << 16) | (g << 8) | b;
        }
        return image;
    }

    /**
     * Returns {@code true} if this document has already been closed.
     *
     * @return {@code true} after {@link #close()} has released the native handle
     */
    public boolean isClosed() {
        return handle.get() == 0L;
    }

    /**
     * Releases the underlying native {@code usvg::Tree}.
     *
     * <p>This method is thread-safe and idempotent: subsequent calls have no effect.</p>
     */
    @Override
    public void close() {
        cleanable.clean();
    }

    private long requireHandle() {
        long h = handle.get();
        if (h == 0L) {
            throw new IllegalStateException("ResvgDocument has already been closed");
        }
        return h;
    }
}
