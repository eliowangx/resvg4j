package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;

/**
 * Package-private resolver and loader for the platform-specific {@code resvg4j} native shared library.
 *
 * <p>When extracting a bundled native library from the classpath, each class loader extracts into an
 * atomically created, owner-only private temporary directory and verifies the full SHA-256 digest
 * without following symbolic links. This prevents shared-tmpdir tampering/TOCTOU attacks and allows
 * multiple independent class loaders in the same JVM to load JNI libraries without path collisions.</p>
 *
 * <p>Failures are never cached so callers can adjust {@code -Dresvg4j.native.path} or
 * {@code -Dresvg4j.native.tempDir} and retry within the same class loader.</p>
 */
final class NativeLoader {

    static final String NATIVE_PATH_PROPERTY = "resvg4j.native.path";
    static final String NATIVE_TEMP_DIR_PROPERTY = "resvg4j.native.tempDir";

    private static final String LIBRARY_BASE_NAME = "resvg4j";
    private static final String RESOURCE_PREFIX = "META-INF/resvg4j/natives/";
    private static final Set<PosixFilePermission> OWNER_RWX =
            PosixFilePermissions.fromString("rwx------");

    private static volatile boolean jniLoaded;
    private static volatile Path extractedPath;
    private static volatile byte[] extractedSha256;

    private NativeLoader() {
    }

    /**
     * Resolves a verified filesystem path to the native shared library, extracting from the
     * classpath into a private owner-only temporary directory if bundled.
     *
     * <p>Returns {@code null} only when no explicit path is configured and no bundled native library
     * exists on the classpath (allowing fallback to {@code java.library.path}).</p>
     */
    static Path resolveLibraryPath() {
        String explicitPath = System.getProperty(NATIVE_PATH_PROPERTY);
        if (explicitPath != null && !explicitPath.isBlank()) {
            Path p = Path.of(explicitPath).toAbsolutePath().normalize();
            if (!Files.isRegularFile(p)) {
                throw new ResvgException(
                        ErrorCode.NATIVE_LOAD_FAILED,
                        "Configured -D" + NATIVE_PATH_PROPERTY + " does not exist or is not a file: " + p
                );
            }
            return p;
        }

        synchronized (NativeLoader.class) {
            Path cached = extractedPath;
            byte[] expectedHash = extractedSha256;
            if (cached != null && expectedHash != null && verifyExtractedFile(cached, expectedHash)) {
                return cached;
            }

            // Cached copy missing or tampered on disk: extract a fresh verified copy into a new private dir.
            extractedPath = null;
            extractedSha256 = null;
            return extractBundledLibrary();
        }
    }

    /**
     * Loads the native shared library for JNI calls. Thread-safe, idempotent on success,
     * and retryable after transient failure.
     */
    static void loadJniLibrary() {
        if (jniLoaded) {
            return;
        }
        synchronized (NativeLoader.class) {
            if (jniLoaded) {
                return;
            }
            Path path = resolveLibraryPath();
            try {
                if (path != null) {
                    System.load(path.toAbsolutePath().toString());
                } else {
                    System.loadLibrary(LIBRARY_BASE_NAME);
                }
                jniLoaded = true;
            } catch (UnsatisfiedLinkError | IllegalCallerException | SecurityException e) {
                throw new ResvgException(
                        ErrorCode.NATIVE_LOAD_FAILED,
                        buildLoadFailureMessage(path, e),
                        e
                );
            }
        }
    }

    static String detectPlatform() {
        return detectPlatform(
                System.getProperty("os.name", ""),
                System.getProperty("os.arch", "")
        );
    }

    static String detectPlatform(String osNameRaw, String osArchRaw) {
        String os = normalizeOs(osNameRaw);
        String arch = normalizeArch(osArchRaw);
        return os + "-" + arch;
    }

    static String libraryFileName(String osNameRaw) {
        String os = normalizeOs(osNameRaw);
        return switch (os) {
            case "macos" -> "lib" + LIBRARY_BASE_NAME + ".dylib";
            case "windows" -> LIBRARY_BASE_NAME + ".dll";
            default -> "lib" + LIBRARY_BASE_NAME + ".so";
        };
    }

    static boolean isMuslLinux() {
        if (!"linux".equals(normalizeOs(System.getProperty("os.name", "")))) {
            return false;
        }
        if (Files.exists(Path.of("/etc/alpine-release"))) {
            return true;
        }
        try (var stream = Files.list(Path.of("/lib"))) {
            return stream.anyMatch(p -> p.getFileName().toString().startsWith("ld-musl-"));
        } catch (IOException | SecurityException ignored) {
            return false;
        }
    }

    private static Path extractBundledLibrary() {
        String osName = System.getProperty("os.name", "");
        String platform = detectPlatform();
        String libFileName = libraryFileName(osName);
        String resourcePath = RESOURCE_PREFIX + platform + "/" + libFileName;

        ClassLoader cl = NativeLoader.class.getClassLoader();
        byte[] bytes;
        try (InputStream in = cl != null
                ? cl.getResourceAsStream(resourcePath)
                : ClassLoader.getSystemResourceAsStream(resourcePath)) {
            if (in == null) {
                return null;
            }
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new ResvgException(
                    ErrorCode.NATIVE_LOAD_FAILED,
                    "Failed to read bundled native library from classpath resource '" + resourcePath + "'",
                    e
            );
        }

        byte[] expectedDigest = sha256(bytes);
        Path baseTempDir = resolveBaseTempDir();
        Path privateDir = null;
        Path target = null;
        try {
            privateDir = createPrivateTempDirectory(baseTempDir);
            if (!Files.isDirectory(privateDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Created private temp path is not a regular directory: " + privateDir);
            }

            target = privateDir.resolve(libFileName);
            writeExclusively(target, bytes);
            restrictFilePermissions(target);

            if (!verifyExtractedFile(target, expectedDigest)) {
                throw new IOException("Integrity check (SHA-256) failed immediately after extraction: " + target);
            }

            // JDK DeleteOnExitHook deletes in LIFO (reverse registration) order:
            // register the parent directory FIRST so the child file is removed before rmdir().
            privateDir.toFile().deleteOnExit();
            target.toFile().deleteOnExit();

            extractedPath = target;
            extractedSha256 = expectedDigest;
            return target;
        } catch (IOException | SecurityException e) {
            cleanupQuietly(target, privateDir);
            throw new ResvgException(
                    ErrorCode.NATIVE_LOAD_FAILED,
                    "Failed to extract bundled native library '" + resourcePath + "' into temporary directory '"
                            + baseTempDir + "'. Ensure the directory is writable or set -D"
                            + NATIVE_TEMP_DIR_PROPERTY + "=/writable/dir or -D"
                            + NATIVE_PATH_PROPERTY + "=/path/to/" + libFileName + ". Cause: " + e.getMessage(),
                    e
            );
        }
    }

    private static Path resolveBaseTempDir() {
        String custom = System.getProperty(NATIVE_TEMP_DIR_PROPERTY);
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom).toAbsolutePath().normalize();
        }
        return Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize();
    }

    private static Path createPrivateTempDirectory(Path baseTempDir) throws IOException {
        Files.createDirectories(baseTempDir);
        if (supportsPosixPermissions()) {
            FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(OWNER_RWX);
            try {
                return Files.createTempDirectory(baseTempDir, "resvg4j-native-", attr);
            } catch (UnsupportedOperationException ignored) {
                // Fall back to default creation if underlying store rejects POSIX attributes.
            }
        }
        Path dir = Files.createTempDirectory(baseTempDir, "resvg4j-native-");
        dir.toFile().setReadable(false, false);
        dir.toFile().setWritable(false, false);
        dir.toFile().setExecutable(false, false);
        dir.toFile().setReadable(true, true);
        dir.toFile().setWritable(true, true);
        dir.toFile().setExecutable(true, true);
        return dir;
    }

    private static void writeExclusively(Path target, byte[] bytes) throws IOException {
        Set<StandardOpenOption> options = Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        if (supportsPosixPermissions()) {
            FileAttribute<Set<PosixFilePermission>> attr = PosixFilePermissions.asFileAttribute(OWNER_RWX);
            try (SeekableByteChannel ch = Files.newByteChannel(target, options, attr)) {
                writeAll(ch, bytes);
                return;
            } catch (UnsupportedOperationException ignored) {
                // Fall back below if file store does not support POSIX attributes.
            }
        }
        try (SeekableByteChannel ch = Files.newByteChannel(target, options)) {
            writeAll(ch, bytes);
        }
    }

    private static void writeAll(SeekableByteChannel channel, byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static void restrictFilePermissions(Path file) throws IOException {
        if (supportsPosixPermissions()) {
            try {
                Files.setPosixFilePermissions(file, OWNER_RWX);
                return;
            } catch (UnsupportedOperationException ignored) {
                // Fall through to java.io.File owner-only flags.
            }
        }
        file.toFile().setReadable(false, false);
        file.toFile().setWritable(false, false);
        file.toFile().setExecutable(false, false);
        file.toFile().setReadable(true, true);
        file.toFile().setWritable(true, true);
        file.toFile().setExecutable(true, true);
    }

    private static boolean supportsPosixPermissions() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    /**
     * Verifies that {@code path} is a regular non-symlink file whose full SHA-256 digest
     * matches {@code expectedSha256}.
     */
    static boolean verifyExtractedFile(Path path, byte[] expectedSha256) {
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            Path parent = path.getParent();
            if (parent != null && !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                return false;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[16 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    md.update(buffer, 0, read);
                }
            }
            return Arrays.equals(expectedSha256, md.digest());
        } catch (IOException | SecurityException | NoSuchAlgorithmException ignored) {
            return false;
        }
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static void cleanupQuietly(Path file, Path dir) {
        if (file != null) {
            try {
                Files.deleteIfExists(file);
            } catch (IOException ignored) {
            }
        }
        if (dir != null) {
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
        }
    }

    private static String normalizeOs(String osNameRaw) {
        String os = osNameRaw.toLowerCase(Locale.ROOT);
        if (os.contains("mac") || os.contains("darwin")) {
            return "macos";
        }
        if (os.contains("win")) {
            return "windows";
        }
        if (os.contains("linux")) {
            return "linux";
        }
        return os.replaceAll("[^a-z0-9]+", "");
    }

    private static String normalizeArch(String osArchRaw) {
        String arch = osArchRaw.toLowerCase(Locale.ROOT);
        if (arch.equals("amd64") || arch.equals("x86_64") || arch.equals("x64")) {
            return "x86_64";
        }
        if (arch.equals("aarch64") || arch.equals("arm64")) {
            return "aarch64";
        }
        return arch.replaceAll("[^a-z0-9_]+", "");
    }

    static String buildLoadFailureMessage(Path path, Throwable error) {
        String platform = detectPlatform();
        StringBuilder sb = new StringBuilder();
        sb.append("Failed to load resvg4j native library for platform '").append(platform).append("'");
        if (path != null) {
            sb.append(" from '").append(path).append("'");
        } else {
            sb.append(" (not found on classpath under '").append(RESOURCE_PREFIX).append(platform)
                    .append("/' or in java.library.path)");
        }
        sb.append(". ");
        if (error instanceof IllegalCallerException) {
            sb.append("Restricted native access was denied by the JVM: pass --enable-native-access=ALL-UNNAMED ")
                    .append("(or grant native access to the resvg4j module). ");
        } else if (isMuslLinux()) {
            sb.append("Detected musl/Alpine Linux environment: prebuilt Linux binaries target glibc; ")
                    .append("use a glibc-based JDK image (e.g. Debian/Ubuntu) or supply a musl-compiled library via -D")
                    .append(NATIVE_PATH_PROPERTY).append("=... ");
        } else {
            sb.append("Ensure the matching resvg4j-natives-").append(platform)
                    .append(" dependency is on the classpath, or set -D")
                    .append(NATIVE_PATH_PROPERTY).append("=/path/to/")
                    .append(libraryFileName(System.getProperty("os.name", "")))
                    .append(". ");
        }
        if (error != null && error.getMessage() != null) {
            sb.append("Cause: ").append(error.getMessage());
        }
        return sb.toString();
    }
}
