package dev.rsgo.resvg4j;

/**
 * Package-private native SPI decoupling public {@code resvg4j} APIs from JNI (Java 17+ baseline)
 * and FFM (Java 22+ via Multi-Release JAR).
 */
interface NativeBridge {

    int FIT_ORIGINAL = 0;
    int FIT_WIDTH = 1;
    int FIT_HEIGHT = 2;
    int FIT_SCALE = 3;

    static int fitType(FitTo fitTo) {
        if (fitTo instanceof FitTo.Original) {
            return FIT_ORIGINAL;
        }
        if (fitTo instanceof FitTo.Width) {
            return FIT_WIDTH;
        }
        if (fitTo instanceof FitTo.Height) {
            return FIT_HEIGHT;
        }
        if (fitTo instanceof FitTo.Scale) {
            return FIT_SCALE;
        }
        throw new ResvgException(ResvgException.ErrorCode.INVALID_OPTIONS, "Unsupported FitTo: " + fitTo);
    }

    static double fitValue(FitTo fitTo) {
        if (fitTo instanceof FitTo.Original) {
            return 0.0d;
        }
        if (fitTo instanceof FitTo.Width w) {
            return w.width();
        }
        if (fitTo instanceof FitTo.Height h) {
            return h.height();
        }
        if (fitTo instanceof FitTo.Scale s) {
            return s.factor();
        }
        throw new ResvgException(ResvgException.ErrorCode.INVALID_OPTIONS, "Unsupported FitTo: " + fitTo);
    }

    String backendName();

    long createOptions(
            float dpi,
            String defaultFontFamily,
            boolean loadSystemFonts,
            int maxInputBytes,
            int maxImageDimension,
            long maxImagePixels
    );

    void loadFontData(long optionsHandle, byte[] fontData);

    void loadFontFile(long optionsHandle, String fontPath);

    void loadFontsDir(long optionsHandle, String dirPath);

    void destroyOptions(long optionsHandle);

    long parseSvg(long optionsHandle, byte[] svgData);

    float getDocumentWidth(long docHandle);

    float getDocumentHeight(long docHandle);

    void destroyDocument(long docHandle);

    byte[] renderToPng(
            long docHandle,
            int fitType,
            double fitValue,
            int backgroundArgb,
            int maxDimension,
            long maxPixels
    );

    byte[] renderToRgba(
            long docHandle,
            int fitType,
            double fitValue,
            int backgroundArgb,
            int maxDimension,
            long maxPixels,
            int[] outDimensions
    );
}
