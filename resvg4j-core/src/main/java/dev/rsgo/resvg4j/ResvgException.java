package dev.rsgo.resvg4j;

import java.util.Objects;

/**
 * Unchecked exception thrown when SVG parsing, option validation, font loading,
 * rendering, or native library loading fails.
 *
 * <p>Callers can inspect {@link #errorCode()} to distinguish recoverable input errors
 * (such as {@link ErrorCode#INVALID_SVG} or {@link ErrorCode#INVALID_OPTIONS}) from
 * environment errors (such as {@link ErrorCode#NATIVE_LOAD_FAILED}).</p>
 */
public final class ResvgException extends RuntimeException {

    /**
     * Structured error codes reported by {@code resvg4j}.
     */
    public enum ErrorCode {
        /** The SVG input is empty, malformed XML, oversized, unsupported, or has zero/non-finite dimensions. */
        INVALID_SVG,
        /** An option or sizing argument is invalid (e.g., non-positive DPI/width/scale or exceeds image bounds). */
        INVALID_OPTIONS,
        /** A font file, font directory, or font byte array could not be read or contained no valid font faces. */
        FONT_LOAD_FAILED,
        /** Pixmap allocation, rasterization, or PNG encoding failed. */
        RENDER_FAILED,
        /** The platform native shared library could not be located, extracted, or loaded into the JVM. */
        NATIVE_LOAD_FAILED,
        /** An unexpected internal error or Rust panic was caught at the native boundary. */
        INTERNAL_ERROR
    }

    private static final long serialVersionUID = 1L;

    /** Structured error code identifying the cause of this failure. */
    private final ErrorCode errorCode;

    /**
     * Constructs a new exception with the specified error code and detail message.
     *
     * @param errorCode structured error category (must not be {@code null})
     * @param message   human-readable explanation of the failure
     */
    public ResvgException(ErrorCode errorCode, String message) {
        super(message);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    /**
     * Constructs a new exception with the specified error code, detail message, and cause.
     *
     * @param errorCode structured error category (must not be {@code null})
     * @param message   human-readable explanation of the failure
     * @param cause     underlying cause, or {@code null}
     */
    public ResvgException(ErrorCode errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = Objects.requireNonNull(errorCode, "errorCode");
    }

    /**
     * Returns the structured error code for this failure.
     *
     * @return non-null {@link ErrorCode}
     */
    public ErrorCode errorCode() {
        return errorCode;
    }

    /**
     * JavaBean-style alias for {@link #errorCode()}.
     *
     * @return non-null {@link ErrorCode}
     */
    public ErrorCode getErrorCode() {
        return errorCode;
    }

    /**
     * Package-private factory invoked from native bridges using an explicit, stable code mapping
     * independent of enum ordinal ordering.
     */
    static ResvgException fromNativeCode(int nativeCode, String message) {
        ErrorCode code = switch (nativeCode) {
            case 0 -> ErrorCode.INVALID_SVG;
            case 1 -> ErrorCode.INVALID_OPTIONS;
            case 2 -> ErrorCode.FONT_LOAD_FAILED;
            case 3 -> ErrorCode.RENDER_FAILED;
            case 4 -> ErrorCode.NATIVE_LOAD_FAILED;
            case 5 -> ErrorCode.INTERNAL_ERROR;
            default -> ErrorCode.INTERNAL_ERROR;
        };
        return new ResvgException(code, message != null ? message : code.name());
    }
}
