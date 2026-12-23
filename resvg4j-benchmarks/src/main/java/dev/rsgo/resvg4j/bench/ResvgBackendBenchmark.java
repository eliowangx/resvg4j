package dev.rsgo.resvg4j.bench;

import com.github.weisj.jsvg.SVGDocument;
import com.github.weisj.jsvg.parser.LoaderContext;
import com.github.weisj.jsvg.parser.SVGLoader;
import com.github.weisj.jsvg.view.ViewBox;
import dev.rsgo.resvg4j.FitTo;
import dev.rsgo.resvg4j.ResvgDocument;
import dev.rsgo.resvg4j.ResvgRenderer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

import javax.imageio.ImageIO;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * JMH benchmark comparing {@code resvg4j} (public API, selectable via {@code -Dresvg4j.backend=ffm|jni})
 * against JSVG.
 *
 * <p>Run on JDK 22+ (e.g. JDK 25):</p>
 * <pre>{@code
 * ./mvnw -Pbenchmarks package -DskipTests
 * java --enable-native-access=ALL-UNNAMED -jar resvg4j-benchmarks/target/benchmarks.jar
 * java -Dresvg4j.backend=jni -jar resvg4j-benchmarks/target/benchmarks.jar
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(value = 1, jvmArgsAppend = {"-Djava.awt.headless=true", "--enable-native-access=ALL-UNNAMED"})
@State(Scope.Benchmark)
public class ResvgBackendBenchmark {

    private static final String ICON_SVG = """
            <svg xmlns="http://www.w3.org/2000/svg" width="400" height="200" viewBox="0 0 400 200">
              <defs>
                <linearGradient id="bgA" x1="0%" y1="0%" x2="100%" y2="100%">
                  <stop offset="0%" stop-color="#3b82f6"/>
                  <stop offset="100%" stop-color="#8b5cf6"/>
                </linearGradient>
                <radialGradient id="orb" cx="35%" cy="35%" r="65%">
                  <stop offset="0%" stop-color="#fef08a"/>
                  <stop offset="60%" stop-color="#f97316"/>
                  <stop offset="100%" stop-color="#dc2626"/>
                </radialGradient>
              </defs>
              <rect x="8" y="8" width="384" height="184" rx="28" fill="url(#bgA)"/>
              <circle cx="105" cy="100" r="56" fill="url(#orb)"/>
              <path d="M190 140 C215 45, 275 45, 300 100 S355 155, 370 60"
                    fill="none" stroke="#ffffff" stroke-width="10" stroke-linecap="round"/>
            </svg>
            """;

    private byte[] svgBytes;
    private ResvgRenderer renderer;
    private ResvgDocument preParsedDoc;
    private SVGLoader jsvgLoader;
    private SVGDocument jsvgDoc;

    @Setup(Level.Trial)
    public void setup() {
        svgBytes = ICON_SVG.getBytes(StandardCharsets.UTF_8);

        renderer = ResvgRenderer.builder()
                .loadSystemFonts(false)
                .build();
        preParsedDoc = renderer.parse(svgBytes);

        jsvgLoader = new SVGLoader();
        jsvgDoc = jsvgLoader.load(new ByteArrayInputStream(svgBytes), null, LoaderContext.createDefault());
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (preParsedDoc != null) preParsedDoc.close();
        if (renderer != null) renderer.close();
    }

    @Benchmark
    public BufferedImage resvg_preParsed_image() {
        return preParsedDoc.renderToImage(FitTo.original());
    }

    @Benchmark
    public byte[] resvg_endToEnd_png() {
        return renderer.renderToPng(svgBytes, FitTo.original());
    }

    @Benchmark
    public byte[] jsvg_endToEnd_png() throws Exception {
        SVGDocument doc = jsvgLoader.load(new ByteArrayInputStream(svgBytes), null, LoaderContext.createDefault());
        BufferedImage img = new BufferedImage(400, 200, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2d = img.createGraphics();
        try {
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2d.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            doc.render(null, g2d, new ViewBox(0, 0, 400, 200));
        } finally {
            g2d.dispose();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(32 * 1024);
        ImageIO.write(img, "PNG", out);
        return out.toByteArray();
    }

    @Benchmark
    public BufferedImage jsvg_preParsed_image() {
        BufferedImage img = new BufferedImage(400, 200, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2d = img.createGraphics();
        try {
            g2d.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2d.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
            g2d.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
            jsvgDoc.render(null, g2d, new ViewBox(0, 0, 400, 200));
        } finally {
            g2d.dispose();
        }
        return img;
    }
}
