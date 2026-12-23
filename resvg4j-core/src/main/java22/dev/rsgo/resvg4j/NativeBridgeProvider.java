package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;

import java.util.Locale;

/**
 * Package-private Multi-Release JAR (Java 22+) override of {@link NativeBridgeProvider}.
 *
 * <p>Selects {@link FfmNativeBridge} (Project Panama FFM) by default on Java 22+, with automatic
 * graceful fallback to {@link JniNativeBridge} if FFM initialization fails. Only successful
 * initialization is cached so transient load failures remain retryable.</p>
 */
final class NativeBridgeProvider {

    static final String BACKEND_PROPERTY = "resvg4j.backend";

    private static volatile NativeBridge cached;

    private NativeBridgeProvider() {
    }

    static NativeBridge get() {
        NativeBridge bridge = cached;
        if (bridge != null) {
            return bridge;
        }
        synchronized (NativeBridgeProvider.class) {
            bridge = cached;
            if (bridge == null) {
                bridge = create();
                cached = bridge;
            }
            return bridge;
        }
    }

    static NativeBridge create() {
        String requested = System.getProperty(BACKEND_PROPERTY, "auto").trim().toLowerCase(Locale.ROOT);
        if ("jni".equals(requested)) {
            return createJni();
        }
        if ("ffm".equals(requested)) {
            return createFfm();
        }
        try {
            return createFfm();
        } catch (ResvgException ffmError) {
            try {
                return createJni();
            } catch (ResvgException jniError) {
                ResvgException combined = new ResvgException(
                        ErrorCode.NATIVE_LOAD_FAILED,
                        "Failed to initialize both FFM and JNI backends. FFM error: "
                                + ffmError.getMessage() + " | JNI fallback error: " + jniError.getMessage(),
                        ffmError
                );
                combined.addSuppressed(jniError);
                throw combined;
            }
        }
    }

    static NativeBridge createJni() {
        return new JniNativeBridge();
    }

    private static NativeBridge createFfm() {
        try {
            return new FfmNativeBridge();
        } catch (ResvgException e) {
            throw e;
        } catch (LinkageError
                 | IllegalCallerException
                 | SecurityException
                 | UnsupportedOperationException
                 | IllegalArgumentException e) {
            throw new ResvgException(
                    ErrorCode.NATIVE_LOAD_FAILED,
                    NativeLoader.buildLoadFailureMessage(null, e),
                    e
            );
        }
    }
}
