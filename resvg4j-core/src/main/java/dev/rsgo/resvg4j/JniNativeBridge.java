package dev.rsgo.resvg4j;

/**
 * Package-private JNI-backed implementation of {@link NativeBridge} (Java 17+ baseline).
 */
final class JniNativeBridge implements NativeBridge {

    JniNativeBridge() {
        NativeLoader.loadJniLibrary();
    }

    @Override
    public String backendName() {
        return "JNI";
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
        return JniNativeMethods.nativeCreateOptions(
                dpi,
                defaultFontFamily,
                loadSystemFonts,
                maxInputBytes,
                maxImageDimension,
                maxImagePixels
        );
    }

    @Override
    public void loadFontData(long optionsHandle, byte[] fontData) {
        JniNativeMethods.nativeLoadFontData(optionsHandle, fontData);
    }

    @Override
    public void loadFontFile(long optionsHandle, String fontPath) {
        JniNativeMethods.nativeLoadFontFile(optionsHandle, fontPath);
    }

    @Override
    public void loadFontsDir(long optionsHandle, String dirPath) {
        JniNativeMethods.nativeLoadFontsDir(optionsHandle, dirPath);
    }

    @Override
    public void destroyOptions(long optionsHandle) {
        JniNativeMethods.nativeDestroyOptions(optionsHandle);
    }

    @Override
    public long parseSvg(long optionsHandle, byte[] svgData) {
        return JniNativeMethods.nativeParseSvg(optionsHandle, svgData);
    }

    @Override
    public float getDocumentWidth(long docHandle) {
        return JniNativeMethods.nativeGetDocumentWidth(docHandle);
    }

    @Override
    public float getDocumentHeight(long docHandle) {
        return JniNativeMethods.nativeGetDocumentHeight(docHandle);
    }

    @Override
    public void destroyDocument(long docHandle) {
        JniNativeMethods.nativeDestroyDocument(docHandle);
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
        return JniNativeMethods.nativeRenderToPng(
                docHandle,
                fitType,
                fitValue,
                backgroundArgb,
                maxDimension,
                maxPixels
        );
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
        return JniNativeMethods.nativeRenderToRgba(
                docHandle,
                fitType,
                fitValue,
                backgroundArgb,
                maxDimension,
                maxPixels,
                outDimensions
        );
    }
}
