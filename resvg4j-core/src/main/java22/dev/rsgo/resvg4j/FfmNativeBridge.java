package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * Package-private Java 22+ Foreign Function &amp; Memory (Project Panama) implementation of
 * {@link NativeBridge}.
 *
 * <p>Binds directly to the C-ABI symbols exported by {@code native/src/c_api.rs} without JNI glue.</p>
 */
final class FfmNativeBridge implements NativeBridge {

    private static final int RESVG_OK = 0;

    private static final StructLayout RESVG_BUFFER_LAYOUT = (ValueLayout.ADDRESS.byteSize() == 8L)
            ? MemoryLayout.structLayout(
                    ValueLayout.ADDRESS.withName("data"),
                    ValueLayout.JAVA_LONG.withName("len"),
                    ValueLayout.JAVA_LONG.withName("cap")
            )
            : MemoryLayout.structLayout(
                    ValueLayout.ADDRESS.withName("data"),
                    MemoryLayout.paddingLayout(4),
                    ValueLayout.JAVA_LONG.withName("len"),
                    ValueLayout.JAVA_LONG.withName("cap")
            );
    private static final long BUF_OFFSET_DATA =
            RESVG_BUFFER_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("data"));
    private static final long BUF_OFFSET_LEN =
            RESVG_BUFFER_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("len"));
    private static final long BUF_OFFSET_CAP =
            RESVG_BUFFER_LAYOUT.byteOffset(MemoryLayout.PathElement.groupElement("cap"));

    private final MethodHandle createOptions;
    private final MethodHandle loadFontData;
    private final MethodHandle loadFontFile;
    private final MethodHandle loadFontsDir;
    private final MethodHandle destroyOptions;
    private final MethodHandle parseSvg;
    private final MethodHandle getDocumentWidth;
    private final MethodHandle getDocumentHeight;
    private final MethodHandle destroyDocument;
    private final MethodHandle renderToPng;
    private final MethodHandle renderToRgba;
    private final MethodHandle bufferFree;
    private final MethodHandle stringFree;

    FfmNativeBridge() {
        // Resolve the native linker BEFORE extracting/dlopening the shared library so JVMs without
        // Panama FFM support fail fast and cleanly fall back to JNI in auto mode.
        Linker linker = Linker.nativeLinker();
        SymbolLookup lookup = loadLibraryLookup();

        this.createOptions = downcall(linker, lookup, "resvg4j_create_options",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_FLOAT,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_BYTE,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.loadFontData = downcall(linker, lookup, "resvg4j_load_font_data",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.loadFontFile = downcall(linker, lookup, "resvg4j_load_font_file",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.loadFontsDir = downcall(linker, lookup, "resvg4j_load_fonts_dir",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.destroyOptions = downcall(linker, lookup, "resvg4j_destroy_options",
                FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG));
        this.parseSvg = downcall(linker, lookup, "resvg4j_parse_svg",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.getDocumentWidth = downcall(linker, lookup, "resvg4j_get_document_width",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.getDocumentHeight = downcall(linker, lookup, "resvg4j_get_document_height",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.destroyDocument = downcall(linker, lookup, "resvg4j_destroy_document",
                FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG));
        this.renderToPng = downcall(linker, lookup, "resvg4j_render_to_png",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_DOUBLE,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.renderToRgba = downcall(linker, lookup, "resvg4j_render_to_rgba",
                FunctionDescriptor.of(
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_DOUBLE,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_LONG,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS
                ));
        this.bufferFree = downcall(linker, lookup, "resvg4j_buffer_free",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_LONG));
        this.stringFree = downcall(linker, lookup, "resvg4j_string_free",
                FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
    }

    private static SymbolLookup loadLibraryLookup() {
        Path path = NativeLoader.resolveLibraryPath();
        try {
            if (path != null) {
                return SymbolLookup.libraryLookup(path, Arena.global());
            }
            return SymbolLookup.libraryLookup(System.mapLibraryName("resvg4j"), Arena.global());
        } catch (IllegalArgumentException | IllegalCallerException | SecurityException | UnsatisfiedLinkError e) {
            throw new ResvgException(
                    ErrorCode.NATIVE_LOAD_FAILED,
                    NativeLoader.buildLoadFailureMessage(path, e),
                    e
            );
        }
    }

    private static MethodHandle downcall(Linker linker, SymbolLookup lookup, String symbol, FunctionDescriptor desc) {
        MemorySegment addr = lookup.find(symbol).orElseThrow(() -> new ResvgException(
                ErrorCode.NATIVE_LOAD_FAILED,
                "Missing C-ABI symbol '" + symbol + "' in native resvg4j library"
        ));
        try {
            return linker.downcallHandle(addr, desc);
        } catch (IllegalCallerException | SecurityException e) {
            throw new ResvgException(
                    ErrorCode.NATIVE_LOAD_FAILED,
                    NativeLoader.buildLoadFailureMessage(null, e),
                    e
            );
        }
    }

    @Override
    public String backendName() {
        return "FFM";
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
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment familySeg = (defaultFontFamily != null)
                    ? arena.allocateFrom(defaultFontFamily, StandardCharsets.UTF_8)
                    : MemorySegment.NULL;
            MemorySegment outHandle = arena.allocate(ValueLayout.JAVA_LONG);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) createOptions.invokeExact(
                    dpi,
                    familySeg,
                    (byte) (loadSystemFonts ? 1 : 0),
                    (long) Math.max(0, maxInputBytes),
                    maxImageDimension,
                    maxImagePixels,
                    outHandle,
                    errCode,
                    errMsg
            );
            checkStatus(status, errCode, errMsg);
            return outHandle.get(ValueLayout.JAVA_LONG, 0);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM createOptions invocation failed", t);
        }
    }

    @Override
    public void loadFontData(long optionsHandle, byte[] fontData) {
        if (fontData == null || fontData.length == 0) {
            throw new ResvgException(ErrorCode.FONT_LOAD_FAILED, "Font data must not be empty");
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment dataSeg = arena.allocateFrom(ValueLayout.JAVA_BYTE, fontData);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) loadFontData.invokeExact(
                    optionsHandle,
                    dataSeg,
                    (long) fontData.length,
                    errCode,
                    errMsg
            );
            checkStatus(status, errCode, errMsg);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM loadFontData invocation failed", t);
        }
    }

    @Override
    public void loadFontFile(long optionsHandle, String fontPath) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pathSeg = (fontPath != null)
                    ? arena.allocateFrom(fontPath, StandardCharsets.UTF_8)
                    : MemorySegment.NULL;
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) loadFontFile.invokeExact(optionsHandle, pathSeg, errCode, errMsg);
            checkStatus(status, errCode, errMsg);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM loadFontFile invocation failed", t);
        }
    }

    @Override
    public void loadFontsDir(long optionsHandle, String dirPath) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment pathSeg = (dirPath != null)
                    ? arena.allocateFrom(dirPath, StandardCharsets.UTF_8)
                    : MemorySegment.NULL;
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) loadFontsDir.invokeExact(optionsHandle, pathSeg, errCode, errMsg);
            checkStatus(status, errCode, errMsg);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM loadFontsDir invocation failed", t);
        }
    }

    @Override
    public void destroyOptions(long optionsHandle) {
        try {
            destroyOptions.invokeExact(optionsHandle);
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM destroyOptions invocation failed", t);
        }
    }

    @Override
    public long parseSvg(long optionsHandle, byte[] svgData) {
        if (svgData == null || svgData.length == 0) {
            throw new ResvgException(ErrorCode.INVALID_SVG, "SVG data must not be null or empty");
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment svgSeg = arena.allocateFrom(ValueLayout.JAVA_BYTE, svgData);
            MemorySegment outDoc = arena.allocate(ValueLayout.JAVA_LONG);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) parseSvg.invokeExact(
                    optionsHandle,
                    svgSeg,
                    (long) svgData.length,
                    outDoc,
                    errCode,
                    errMsg
            );
            checkStatus(status, errCode, errMsg);
            return outDoc.get(ValueLayout.JAVA_LONG, 0);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM parseSvg invocation failed", t);
        }
    }

    @Override
    public float getDocumentWidth(long docHandle) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment outWidth = arena.allocate(ValueLayout.JAVA_FLOAT);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) getDocumentWidth.invokeExact(docHandle, outWidth, errCode, errMsg);
            checkStatus(status, errCode, errMsg);
            return outWidth.get(ValueLayout.JAVA_FLOAT, 0);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM getDocumentWidth invocation failed", t);
        }
    }

    @Override
    public float getDocumentHeight(long docHandle) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment outHeight = arena.allocate(ValueLayout.JAVA_FLOAT);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) getDocumentHeight.invokeExact(docHandle, outHeight, errCode, errMsg);
            checkStatus(status, errCode, errMsg);
            return outHeight.get(ValueLayout.JAVA_FLOAT, 0);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM getDocumentHeight invocation failed", t);
        }
    }

    @Override
    public void destroyDocument(long docHandle) {
        try {
            destroyDocument.invokeExact(docHandle);
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM destroyDocument invocation failed", t);
        }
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
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment outBuf = arena.allocate(RESVG_BUFFER_LAYOUT);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) renderToPng.invokeExact(
                    docHandle,
                    fitType,
                    fitValue,
                    backgroundArgb,
                    maxDimension,
                    maxPixels,
                    outBuf,
                    errCode,
                    errMsg
            );
            checkStatus(status, errCode, errMsg);
            return copyAndFreeBuffer(outBuf);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM renderToPng invocation failed", t);
        }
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
        if (outDimensions == null || outDimensions.length < 2) {
            throw new ResvgException(ErrorCode.INVALID_OPTIONS, "outDimensions must have length >= 2");
        }
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment outBuf = arena.allocate(RESVG_BUFFER_LAYOUT);
            MemorySegment outWidth = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment outHeight = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errCode = arena.allocate(ValueLayout.JAVA_INT);
            MemorySegment errMsg = arena.allocate(ValueLayout.ADDRESS);

            int status = (int) renderToRgba.invokeExact(
                    docHandle,
                    fitType,
                    fitValue,
                    backgroundArgb,
                    maxDimension,
                    maxPixels,
                    outBuf,
                    outWidth,
                    outHeight,
                    errCode,
                    errMsg
            );
            checkStatus(status, errCode, errMsg);
            outDimensions[0] = outWidth.get(ValueLayout.JAVA_INT, 0);
            outDimensions[1] = outHeight.get(ValueLayout.JAVA_INT, 0);
            return copyAndFreeBuffer(outBuf);
        } catch (ResvgException e) {
            throw e;
        } catch (Error e) {
            throw e;
        } catch (Throwable t) {
            throw new ResvgException(ErrorCode.INTERNAL_ERROR, "FFM renderToRgba invocation failed", t);
        }
    }

    private byte[] copyAndFreeBuffer(MemorySegment bufSeg) {
        MemorySegment dataPtr = bufSeg.get(ValueLayout.ADDRESS, BUF_OFFSET_DATA);
        long len = bufSeg.get(ValueLayout.JAVA_LONG, BUF_OFFSET_LEN);
        long cap = bufSeg.get(ValueLayout.JAVA_LONG, BUF_OFFSET_CAP);
        try {
            if (dataPtr.equals(MemorySegment.NULL) || len <= 0) {
                return new byte[0];
            }
            if (len > Integer.MAX_VALUE - 8L) {
                throw new ResvgException(
                        ErrorCode.RENDER_FAILED,
                        "Native output buffer exceeds maximum Java byte[] size: " + len
                );
            }
            return dataPtr.reinterpret(len).toArray(ValueLayout.JAVA_BYTE);
        } finally {
            freeBuffer(dataPtr, len, cap);
        }
    }

    private void checkStatus(int status, MemorySegment errCodeSeg, MemorySegment errMsgPtrSeg) {
        if (status == RESVG_OK) {
            return;
        }
        int code = errCodeSeg.get(ValueLayout.JAVA_INT, 0);
        MemorySegment msgPtr = errMsgPtrSeg.get(ValueLayout.ADDRESS, 0);
        String message;
        if (msgPtr.equals(MemorySegment.NULL)) {
            message = "Native error code " + code;
        } else {
            try {
                message = msgPtr.reinterpret(Integer.MAX_VALUE).getString(0, StandardCharsets.UTF_8);
            } finally {
                freeString(msgPtr);
            }
        }
        throw ResvgException.fromNativeCode(code, message);
    }

    private void freeBuffer(MemorySegment dataPtr, long len, long cap) {
        if (dataPtr.equals(MemorySegment.NULL) || cap <= 0) {
            return;
        }
        try {
            bufferFree.invokeExact(dataPtr, len, cap);
        } catch (Throwable ignored) {
            // Best-effort cleanup in finally block.
        }
    }

    private void freeString(MemorySegment msgPtr) {
        if (msgPtr.equals(MemorySegment.NULL)) {
            return;
        }
        try {
            stringFree.invokeExact(msgPtr);
        } catch (Throwable ignored) {
            // Best-effort cleanup in finally block.
        }
    }
}
