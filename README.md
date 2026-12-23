# resvg4j

[![CI](https://github.com/eliowangx/resvg4j/actions/workflows/ci.yml/badge.svg)](https://github.com/eliowangx/resvg4j/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/dev.rsgo/resvg4j.svg)](https://central.sonatype.com/artifact/dev.rsgo/resvg4j)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-17%2B-orange.svg)](pom.xml)

High-performance Java bindings for the Rust [**`resvg`**](https://github.com/linebender/resvg) SVG rendering library (`usvg` + `tiny-skia` + `fontdb`).

- **Zero native setup**: Prebuilt native shared libraries packaged per platform; no Rust toolchain required at runtime.
- **Java 17+ Multi-Release JAR** (CI-tested on JDK 17 / 21 / 25): Automatically routes to **FFM (Project Panama)** on Java 22+ and **JNI** on Java 17–21 with zero API changes, automatic JNI fallback, and optional `-Dresvg4j.backend=jni|ffm` override.
- **Pixel-accurate & fast**: Single coarse-grained native boundary (`SVG bytes -> PNG / straight-alpha RGBA`), with proper premultiplied-to-straight alpha demultiplication for `BufferedImage.TYPE_INT_ARGB`.
- **Docker-friendly fonts**: First-class `loadFont(Path)`, `loadFont(byte[])`, and `loadFontsDir(Path)` APIs to eliminate CJK `□□□` tofu glyphs in minimal Linux containers.
- **Safe by default**: Local filesystem `<image href>` reads are blocked by default; SVGZ decompression, nested SVGs, embedded raster images, and output pixel budgets are strictly bounded.

## Quickstart

### Maven Dependencies

**Option A — All platforms (zero-config):**

```xml
<dependency>
    <groupId>dev.rsgo</groupId>
    <artifactId>resvg4j</artifactId>
    <version>0.1.0</version>
</dependency>
```

**Option B — Slim Docker image (core + single platform native):**

```xml
<dependency>
    <groupId>dev.rsgo</groupId>
    <artifactId>resvg4j-core</artifactId>
    <version>0.1.0</version>
</dependency>
<dependency>
    <groupId>dev.rsgo</groupId>
    <artifactId>resvg4j-natives-linux-x86_64</artifactId>
    <version>0.1.0</version>
</dependency>
```

### Usage

```java
// 1. One-line static rendering (lazily caches system fonts)
byte[] png = Resvg.renderToPng(svgBytes, FitTo.width(1200));
BufferedImage image = Resvg.renderToImage(svgString, FitTo.scale(2.0f));
Resvg.renderToPngFile(svgBytes, Path.of("output.png"), FitTo.height(600));

// 2. Reusable, immutable, thread-safe renderer (recommended for servers & Docker)
try (ResvgRenderer renderer = ResvgRenderer.builder()
        .dpi(144f)
        .defaultFontFamily("Noto Sans SC")
        .loadSystemFonts(false) // faster startup in minimal Docker images
        .loadFontsDir(Path.of("/app/fonts"))
        .backgroundColor(0xFFFFFFFF)
        .maxImageDimension(16_384)
        .build()) {

    try (ResvgDocument doc = renderer.parse(svgBytes)) {
        byte[] thumb = doc.renderToPng(FitTo.width(400));
        byte[] hd    = doc.renderToPng(FitTo.scale(2.0f));
        BufferedImage img = doc.renderToImage(FitTo.original());
    }
}
```

## Supported Platforms

| Platform | Artifact | Shared Library |
| :--- | :--- | :--- |
| Linux x86_64 (glibc >= 2.17) | `resvg4j-natives-linux-x86_64` | `libresvg4j.so` |
| Linux ARM64 (glibc >= 2.17) | `resvg4j-natives-linux-aarch64` | `libresvg4j.so` |
| macOS Apple Silicon | `resvg4j-natives-macos-aarch64` | `libresvg4j.dylib` |
| macOS Intel | `resvg4j-natives-macos-x86_64` | `libresvg4j.dylib` |
| Windows x86_64 | `resvg4j-natives-windows-x86_64` | `resvg4j.dll` |

Optional JVM flags (JDK 24+ native access notice, custom native library path, or custom temp extraction directory):

```bash
# Silence restricted native access warnings on JDK 24+
java --enable-native-access=ALL-UNNAMED -jar app.jar

# Override native library path or temp extraction directory
java -Dresvg4j.native.path=/path/to/libresvg4j.so -jar app.jar
java -Dresvg4j.native.tempDir=/writable/tmp -jar app.jar
```

## Building Locally

```bash
# 1. Build the Rust cdylib and stage it into native/dist/<platform>/
./scripts/stage-native.sh

# 2. Build all Maven modules and run unit + classpath umbrella tests
./mvnw verify
```

## License

Licensed under the [Apache License, Version 2.0](LICENSE). Copyright 2026 eliowangx.
