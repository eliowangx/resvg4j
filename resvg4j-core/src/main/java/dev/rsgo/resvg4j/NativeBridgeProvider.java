package dev.rsgo.resvg4j;

import dev.rsgo.resvg4j.ResvgException.ErrorCode;

import java.util.Locale;

/**
 * Package-private provider for the active {@link NativeBridge} implementation (Java 17–21 baseline).
 *
 * <p>Only successful bridge initialization is cached; transient load failures throw
 * {@link ResvgException} with {@link ErrorCode#NATIVE_LOAD_FAILED} and allow retry after
 * fixing configuration without poisoning class initialization.</p>
 *
 * <p>In Multi-Release JAR packaging, {@code META-INF/versions/22/dev/rsgo/resvg4j/NativeBridgeProvider.class}
 * overrides this class on Java 22+ to select {@code FfmNativeBridge} by default.</p>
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
        if ("ffm".equals(requested)) {
            throw new ResvgException(
                    ErrorCode.NATIVE_LOAD_FAILED,
                    "FFM backend requires Java 22+ and a Multi-Release resvg4j-core JAR (running on Java "
                            + Runtime.version().feature() + ")"
            );
        }
        return createJni();
    }

    static NativeBridge createJni() {
        return new JniNativeBridge();
    }
}
