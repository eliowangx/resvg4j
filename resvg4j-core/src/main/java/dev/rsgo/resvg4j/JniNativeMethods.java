package dev.rsgo.resvg4j;

/**
 * Package-private JNI method declarations bound to {@code native/src/jni_bridge.rs}.
 */
final class JniNativeMethods {

    private JniNativeMethods() {
    }

    static native long nativeCreateOptions(
            float dpi,
            String defaultFontFamily,
            boolean loadSystemFonts,
            int maxInputBytes,
            int maxImageDimension,
            long maxImagePixels
    );

    static native void nativeLoadFontData(long optionsHandle, byte[] fontData);

    static native void nativeLoadFontFile(long optionsHandle, String fontPath);

    static native void nativeLoadFontsDir(long optionsHandle, String dirPath);

    static native void nativeDestroyOptions(long optionsHandle);

    static native long nativeParseSvg(long optionsHandle, byte[] svgData);

    static native float nativeGetDocumentWidth(long docHandle);

    static native float nativeGetDocumentHeight(long docHandle);

    static native void nativeDestroyDocument(long docHandle);

    static native byte[] nativeRenderToPng(
            long docHandle,
            int fitType,
            double fitValue,
            int backgroundArgb,
            int maxDimension,
            long maxPixels
    );

    static native byte[] nativeRenderToRgba(
            long docHandle,
            int fitType,
            double fitValue,
            int backgroundArgb,
            int maxDimension,
            long maxPixels,
            int[] outDimensions
    );
}
