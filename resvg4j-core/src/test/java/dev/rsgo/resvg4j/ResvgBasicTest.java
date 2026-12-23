package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class ResvgBasicTest {

    private static final String RECT_SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="200" height="100" viewBox="0 0 200 100">
              <rect x="0" y="0" width="100" height="100" fill="#ff0000"/>
              <rect x="100" y="0" width="100" height="100" fill="#00ff00"/>
            </svg>
            """;

    private static final String SEMI_TRANSPARENT_SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="64" height="64">
              <rect x="0" y="0" width="64" height="64" fill="rgb(255, 0, 0)" fill-opacity="0.5"/>
            </svg>
            """;

    private static final String GRADIENT_FILTER_CN_SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="600" height="240" viewBox="0 0 600 240">
              <defs>
                <linearGradient id="bg" x1="0%" y1="0%" x2="100%" y2="100%">
                  <stop offset="0%" stop-color="#0f172a"/>
                  <stop offset="50%" stop-color="#1d4ed8"/>
                  <stop offset="100%" stop-color="#06b6d4"/>
                </linearGradient>
                <filter id="shadow" x="-10%" y="-10%" width="120%" height="120%">
                  <feGaussianBlur in="SourceAlpha" stdDeviation="4" result="blur"/>
                  <feOffset in="blur" dx="2" dy="4" result="offsetBlur"/>
                  <feMerge>
                    <feMergeNode in="offsetBlur"/>
                    <feMergeNode in="SourceGraphic"/>
                  </feMerge>
                </filter>
              </defs>
              <rect x="12" y="12" width="576" height="216" rx="24" fill="url(#bg)" filter="url(#shadow)"/>
              <circle cx="96" cy="120" r="42" fill="#f59e0b" fill-opacity="0.9"/>
              <text x="164" y="112" font-size="34" font-weight="700" fill="#ffffff"
                    font-family="PingFang SC, Hiragino Sans GB, Noto Sans CJK SC, Microsoft YaHei, sans-serif">
                resvg4j 高性能 SVG 渲染
              </text>
              <text x="164" y="156" font-size="20" fill="#e0f2fe"
                    font-family="PingFang SC, Hiragino Sans GB, Noto Sans CJK SC, Microsoft YaHei, sans-serif">
                渐变 · 高斯模糊滤镜 · 中文排版 · JNI/FFM
              </text>
            </svg>
            """;

    @Test
    void backendNameReportsJni() {
        assertEquals("JNI", Resvg.backendName());
    }

    @Test
    void rendersBasicShapesToPngAndBufferedImage() throws IOException {
        byte[] png = Resvg.renderToPng(RECT_SVG);
        assertPngHeader(png);

        BufferedImage fromPng = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(fromPng);
        assertEquals(200, fromPng.getWidth());
        assertEquals(100, fromPng.getHeight());

        BufferedImage direct = Resvg.renderToImage(RECT_SVG.getBytes(StandardCharsets.UTF_8));
        assertEquals(BufferedImage.TYPE_INT_ARGB, direct.getType());
        assertEquals(200, direct.getWidth());
        assertEquals(100, direct.getHeight());

        assertEquals(0xFFFF0000, direct.getRGB(50, 50));
        assertEquals(0xFF00FF00, direct.getRGB(150, 50));
        assertEquals(direct.getRGB(50, 50), fromPng.getRGB(50, 50));
        assertEquals(direct.getRGB(150, 50), fromPng.getRGB(150, 50));
    }

    @Test
    void demultipliesSemiTransparentAlphaAccurately() throws IOException {
        BufferedImage direct = Resvg.renderToImage(SEMI_TRANSPARENT_SVG, FitTo.original());
        int argb = direct.getRGB(32, 32);
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;

        assertTrue(r >= 250, "Expected demultiplied R >= 250, got " + r);
        assertEquals(0, g);
        assertEquals(0, b);
        assertTrue(Math.abs(a - 128) <= 2, "Expected alpha ≈ 128, got " + a);

        byte[] png = Resvg.renderToPng(SEMI_TRANSPARENT_SVG);
        BufferedImage fromPng = ImageIO.read(new ByteArrayInputStream(png));
        int pngArgb = fromPng.getRGB(32, 32);
        assertEquals(a, (pngArgb >>> 24) & 0xFF);
        assertTrue(Math.abs(r - ((pngArgb >>> 16) & 0xFF)) <= 2);
    }

    @Test
    void appliesBackgroundColorWhenAlphaNonZero() {
        String tinyDot = """
                <svg xmlns="http://www.w3.org/2000/svg" width="40" height="40">
                  <rect x="18" y="18" width="4" height="4" fill="#ff0000"/>
                </svg>
                """;

        try (ResvgRenderer transparent = ResvgRenderer.builder().loadSystemFonts(false).build();
             ResvgRenderer whiteBg = ResvgRenderer.builder().loadSystemFonts(false).backgroundColor(0xFFFFFFFF).build();
             ResvgRenderer customBg = ResvgRenderer.builder().loadSystemFonts(false).backgroundColor(0xFF112233).build()) {

            BufferedImage imgTransparent = transparent.renderToImage(tinyDot);
            assertEquals(0x00000000, imgTransparent.getRGB(2, 2));
            assertEquals(0xFFFF0000, imgTransparent.getRGB(20, 20));

            BufferedImage imgWhite = whiteBg.renderToImage(tinyDot);
            assertEquals(0xFFFFFFFF, imgWhite.getRGB(2, 2));
            assertEquals(0xFFFF0000, imgWhite.getRGB(20, 20));

            BufferedImage imgCustom = customBg.renderToImage(tinyDot);
            assertEquals(0xFF112233, imgCustom.getRGB(2, 2));
        }
    }

    @Test
    void supportsAllFitToModesAndDocumentReuse(@TempDir Path tempDir) throws IOException {
        try (ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(false).dpi(144f).build();
             ResvgDocument doc = renderer.parse(RECT_SVG)) {

            assertEquals(200.0f, doc.width(), 0.01f);
            assertEquals(100.0f, doc.height(), 0.01f);

            BufferedImage orig = doc.renderToImage(FitTo.original());
            assertEquals(200, orig.getWidth());
            assertEquals(100, orig.getHeight());

            BufferedImage byWidth = doc.renderToImage(FitTo.width(400));
            assertEquals(400, byWidth.getWidth());
            assertEquals(200, byWidth.getHeight());

            BufferedImage byHeight = doc.renderToImage(FitTo.height(150));
            assertEquals(300, byHeight.getWidth());
            assertEquals(150, byHeight.getHeight());

            BufferedImage byScale = doc.renderToImage(FitTo.scale(2.5f));
            assertEquals(500, byScale.getWidth());
            assertEquals(250, byScale.getHeight());

            Path outFile = tempDir.resolve("nested/scaled.png");
            doc.renderToPngFile(outFile, FitTo.width(320));
            assertTrue(Files.isRegularFile(outFile));
            BufferedImage readBack = ImageIO.read(outFile.toFile());
            assertEquals(320, readBack.getWidth());
            assertEquals(160, readBack.getHeight());
        }
    }

    @Test
    void rendersGradientFilterAndChineseTextToHighResPng() throws IOException {
        byte[] png = Resvg.renderToPng(GRADIENT_FILTER_CN_SVG, FitTo.scale(2.0f));
        assertPngHeader(png);

        BufferedImage img = ImageIO.read(new ByteArrayInputStream(png));
        assertNotNull(img);
        assertEquals(1200, img.getWidth());
        assertEquals(480, img.getHeight());

        int brightTextPixels = 0;
        for (int y = 140; y < 360; y++) {
            for (int x = 320; x < 1120; x++) {
                int rgb = img.getRGB(x, y);
                int r = (rgb >>> 16) & 0xFF;
                int g = (rgb >>> 8) & 0xFF;
                int b = rgb & 0xFF;
                if (r > 220 && g > 220 && b > 220) {
                    brightTextPixels++;
                }
            }
        }
        assertTrue(brightTextPixels > 1500,
                "Expected visible rendered Chinese & Latin text pixels, found only " + brightTextPixels);

        Path outPath = Path.of("target/test-output/chinese-gradient-demo.png");
        Files.createDirectories(outPath.getParent());
        Files.write(outPath, png);
    }

    @Test
    void loadsCustomFontsFromFileBytesAndDirectory(@TempDir Path tempDir) throws IOException {
        Optional<HostFont> hostFontOpt = findHostTtfFont();
        assertTrue(hostFontOpt.isPresent(), "Expected at least one local TTF font on test host");
        HostFont hostFont = hostFontOpt.get();

        String textSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" width="320" height="80">
                  <text x="16" y="56" font-size="42" fill="#000000" font-family="%s">Hello 123</text>
                </svg>
                """.formatted(hostFont.family());

        try (ResvgRenderer noFonts = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .defaultFontFamily(hostFont.family())
                .build()) {
            BufferedImage blank = noFonts.renderToImage(textSvg);
            assertEquals(0, countOpaquePixels(blank), "Expected no glyphs without loaded fonts");
        }

        try (ResvgRenderer byFile = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .defaultFontFamily(hostFont.family())
                .loadFont(hostFont.path())
                .build()) {
            BufferedImage img = byFile.renderToImage(textSvg);
            assertTrue(countOpaquePixels(img) > 100, "Expected text pixels rendered via loadFont(Path)");
        }

        byte[] fontBytes = Files.readAllBytes(hostFont.path());
        try (ResvgRenderer byBytes = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .defaultFontFamily(hostFont.family())
                .loadFont(fontBytes)
                .build()) {
            BufferedImage img = byBytes.renderToImage(textSvg);
            assertTrue(countOpaquePixels(img) > 100, "Expected text pixels rendered via loadFont(byte[])");
        }

        Path fontsDir = tempDir.resolve("custom-fonts");
        Files.createDirectories(fontsDir);
        Files.copy(hostFont.path(), fontsDir.resolve(hostFont.path().getFileName()));
        try (ResvgRenderer byDir = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .defaultFontFamily(hostFont.family())
                .loadFontsDir(fontsDir)
                .build()) {
            BufferedImage img = byDir.renderToImage(textSvg);
            assertTrue(countOpaquePixels(img) > 100, "Expected text pixels rendered via loadFontsDir(Path)");
        }
    }

    @Test
    void blocksHostFilesystemImageHrefByDefaultButAllowsBoundedDataUri(@TempDir Path tempDir) throws IOException {
        BufferedImage secretImg = new BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 8; y++) {
            for (int x = 0; x < 8; x++) {
                secretImg.setRGB(x, y, 0xFF334455);
            }
        }
        Path secretFile = tempDir.resolve("secret.png");
        ImageIO.write(secretImg, "PNG", secretFile.toFile());
        byte[] secretPngBytes = Files.readAllBytes(secretFile);

        String localFileSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                  <image href="%s" x="0" y="0" width="8" height="8"/>
                </svg>
                """.formatted(secretFile.toAbsolutePath());

        String dataUriSvg = """
                <svg xmlns="http://www.w3.org/2000/svg" width="8" height="8">
                  <image href="data:image/png;base64,%s" x="0" y="0" width="8" height="8"/>
                </svg>
                """.formatted(Base64.getEncoder().encodeToString(secretPngBytes));

        try (ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(false).build()) {
            BufferedImage blocked = renderer.renderToImage(localFileSvg);
            assertEquals(0x00000000, blocked.getRGB(4, 4),
                    "Local filesystem <image href> must be blocked by default");

            BufferedImage embedded = renderer.renderToImage(dataUriSvg);
            assertEquals(0xFF334455, embedded.getRGB(4, 4),
                    "Bounded data:image/png URI should still render");
        }
    }

    @Test
    void enforcesMaxInputBytesOnRawSvgAndCompressedSvgz() throws IOException {
        String bigSvg = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"8\" height=\"8\"><!-- "
                + "A".repeat(25_000)
                + " --><rect width=\"8\" height=\"8\" fill=\"#ff0000\"/></svg>";

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(bigSvg.getBytes(StandardCharsets.UTF_8));
        }
        byte[] svgz = baos.toByteArray();
        assertTrue(svgz.length < 512, "Compressed SVGZ should be small");

        try (ResvgRenderer tight = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxInputBytes(4_096)
                .build()) {
            assertErrorCode(ErrorCode.INVALID_SVG, () -> tight.parse(svgz));
            assertErrorCode(ErrorCode.INVALID_SVG, () -> tight.parse(bigSvg));
        }

        try (ResvgRenderer generous = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxInputBytes(64 * 1024)
                .build()) {
            BufferedImage img = generous.renderToImage(svgz);
            assertEquals(8, img.getWidth());
            assertEquals(8, img.getHeight());
            assertEquals(0xFFFF0000, img.getRGB(4, 4));
        }
    }

    @Test
    void rejectsOverflowingDimensionsAndPixelBudgetsBeforeAllocation() {
        try (ResvgRenderer renderer = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxImageDimension(65_536)
                .maxImagePixels(ResvgRenderer.MAX_ALLOWED_IMAGE_PIXELS)
                .build()) {
            // RECT_SVG is 200x100 -> width=32768 computes 32768x16384 = 536,870,912 pixels = 2 GiB (overflows Java int)
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> renderer.renderToImage(RECT_SVG, FitTo.width(32_768)));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> renderer.renderToPng(RECT_SVG, FitTo.width(32_768)));
        }

        try (ResvgRenderer lowPixelBudget = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxImagePixels(1_000L)
                .build()) {
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> lowPixelBudget.renderToImage(RECT_SVG));
        }
    }

    @Test
    void loadFontsDirRejectsCorruptDirAndAcceptsEmptyDir(@TempDir Path tempDir) throws IOException {
        Path emptyDir = tempDir.resolve("empty-fonts");
        Files.createDirectories(emptyDir);
        try (ResvgRenderer r = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFontsDir(emptyDir)
                .build()) {
            assertFalse(r.isClosed());
        }

        Path corruptDir = tempDir.resolve("corrupt-fonts");
        Files.createDirectories(corruptDir);
        Files.writeString(corruptDir.resolve("broken.ttf"), "not a valid font file");
        assertErrorCode(ErrorCode.FONT_LOAD_FAILED, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFontsDir(corruptDir)
                .build());
    }

    @Test
    void publicApiSurfaceDoesNotExposeInternalOrWireFormats() {
        // FitTo must not expose internal wire discriminators or float-narrowed fitValue()
        for (Field f : FitTo.class.getFields()) {
            assertFalse(f.getName().startsWith("TYPE_"), "Unexpected public wire constant on FitTo: " + f.getName());
        }
        for (Method m : FitTo.class.getMethods()) {
            assertNotEquals("fitType", m.getName(), "Unexpected public wire method FitTo.fitType()");
            assertNotEquals("fitValue", m.getName(), "Unexpected public wire method FitTo.fitValue()");
        }
        // Verify exact double precision for large FitTo.Width integers (> 2^24)
        assertEquals(16_777_217.0d, NativeBridge.fitValue(FitTo.width(16_777_217)));

        // ResvgException must not expose public ordinal factory of(int, String)
        for (Method m : ResvgException.class.getMethods()) {
            if (Modifier.isPublic(m.getModifiers())) {
                assertNotEquals("of", m.getName(), "Unexpected public ResvgException.of()");
            }
        }

        // Package-private implementation classes must NOT be public
        assertFalse(Modifier.isPublic(NativeBridge.class.getModifiers()));
        assertFalse(Modifier.isPublic(NativeBridgeProvider.class.getModifiers()));
        assertFalse(Modifier.isPublic(NativeLoader.class.getModifiers()));
        assertFalse(Modifier.isPublic(ResvgCleaner.class.getModifiers()));
    }

    @Test
    void mapsErrorsToStructuredResvgExceptionCodes(@TempDir Path tempDir) throws IOException {
        try (ResvgRenderer renderer = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .maxImageDimension(256)
                .build()) {

            assertErrorCode(ErrorCode.INVALID_SVG, () -> renderer.parse("<svg><broken"));
            assertErrorCode(ErrorCode.INVALID_SVG, () -> renderer.parse(""));
            assertErrorCode(ErrorCode.INVALID_SVG, () -> renderer.parse((byte[]) null));
            assertErrorCode(ErrorCode.INVALID_SVG, () -> renderer.parse(
                    "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"0\" height=\"0\"></svg>"));

            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.width(0));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.width(-5));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.height(0));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.scale(0.0f));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.scale(-2.0f));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.scale(Float.NaN));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> FitTo.scale(Float.POSITIVE_INFINITY));

            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> ResvgRenderer.builder().dpi(0f));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> ResvgRenderer.builder().dpi(-96f));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> ResvgRenderer.builder().dpi(Float.NaN));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> ResvgRenderer.builder().maxImageDimension(0));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> ResvgRenderer.builder().maxImagePixels(0));
            assertErrorCode(ErrorCode.INVALID_OPTIONS,
                    () -> ResvgRenderer.builder().maxImagePixels(ResvgRenderer.MAX_ALLOWED_IMAGE_PIXELS + 1));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> ResvgRenderer.builder().maxInputBytes(0));

            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> renderer.renderToPng(RECT_SVG, FitTo.width(512)));
            assertErrorCode(ErrorCode.INVALID_OPTIONS, () -> renderer.renderToImage(RECT_SVG, FitTo.scale(5.0f)));
        }

        assertErrorCode(ErrorCode.FONT_LOAD_FAILED, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFont(tempDir.resolve("does-not-exist.ttf"))
                .build());

        assertErrorCode(ErrorCode.FONT_LOAD_FAILED, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFont("not-a-valid-ttf".getBytes(StandardCharsets.UTF_8))
                .build());

        assertErrorCode(ErrorCode.FONT_LOAD_FAILED, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFontsDir(tempDir.resolve("missing-font-dir"))
                .build());

        Path garbageFont = tempDir.resolve("garbage.ttf");
        Files.writeString(garbageFont, "corrupted font payload");
        assertErrorCode(ErrorCode.FONT_LOAD_FAILED, () -> ResvgRenderer.builder()
                .loadSystemFonts(false)
                .loadFont(garbageFont)
                .build());
    }

    @Test
    void repeatedCloseIsIdempotentAndRejectsSubsequentUse() {
        ResvgRenderer renderer = ResvgRenderer.builder().loadSystemFonts(false).build();
        ResvgDocument doc = renderer.parse(RECT_SVG);

        assertFalse(doc.isClosed());
        doc.close();
        doc.close();
        doc.close();
        assertTrue(doc.isClosed());

        assertThrows(IllegalStateException.class, doc::width);
        assertThrows(IllegalStateException.class, doc::height);
        assertThrows(IllegalStateException.class, doc::renderToPng);
        assertThrows(IllegalStateException.class, doc::renderToImage);

        assertFalse(renderer.isClosed());
        renderer.close();
        renderer.close();
        renderer.close();
        assertTrue(renderer.isClosed());

        assertThrows(IllegalStateException.class, () -> renderer.parse(RECT_SVG));
        assertThrows(IllegalStateException.class, () -> renderer.renderToPng(RECT_SVG));
    }

    @Test
    void nativeLoaderDetectsCurrentPlatform() {
        String platform = NativeLoader.detectPlatform();
        assertNotNull(platform);
        assertTrue(platform.contains("-"), "Expected normalized '<os>-<arch>', got: " + platform);
        assertNotNull(NativeLoader.resolveLibraryPath(), "Expected native path resolved in local test environment");
    }

    private static void assertPngHeader(byte[] png) {
        assertNotNull(png);
        assertTrue(png.length > 32, "PNG output unexpectedly small: " + png.length);
        byte[] sig = new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A};
        for (int i = 0; i < sig.length; i++) {
            assertEquals(sig[i], png[i], "PNG signature mismatch at byte " + i);
        }
    }

    private static void assertErrorCode(ErrorCode expected, Runnable action) {
        ResvgException ex = assertThrows(ResvgException.class, action::run);
        assertEquals(expected, ex.errorCode(), "Unexpected errorCode with message: " + ex.getMessage());
    }

    private static int countOpaquePixels(BufferedImage img) {
        int count = 0;
        for (int y = 0; y < img.getHeight(); y++) {
            for (int x = 0; x < img.getWidth(); x++) {
                int alpha = (img.getRGB(x, y) >>> 24) & 0xFF;
                if (alpha > 16) {
                    count++;
                }
            }
        }
        return count;
    }

    private record HostFont(Path path, String family) {
    }

    private static Optional<HostFont> findHostTtfFont() {
        List<HostFont> candidates = List.of(
                new HostFont(Path.of("/System/Library/Fonts/Geneva.ttf"), "Geneva"),
                new HostFont(Path.of("/System/Library/Fonts/Monaco.ttf"), "Monaco"),
                new HostFont(Path.of("/System/Library/Fonts/Supplemental/Arial.ttf"), "Arial"),
                new HostFont(Path.of("/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf"), "DejaVu Sans"),
                new HostFont(Path.of("/usr/share/fonts/truetype/liberation/LiberationSans-Regular.ttf"), "Liberation Sans"),
                new HostFont(Path.of("C:\\Windows\\Fonts\\arial.ttf"), "Arial")
        );
        return candidates.stream()
                .filter(c -> Files.isRegularFile(c.path()))
                .findFirst();
    }
}
