package dev.rsgo.resvg4j;

/**
 * Target output sizing strategy when rasterizing an SVG document.
 *
 * <p>All numeric parameters are validated eagerly and must be strictly positive and finite;
 * invalid values throw {@link ResvgException} with {@link ResvgException.ErrorCode#INVALID_OPTIONS}.</p>
 */
public sealed interface FitTo permits FitTo.Original, FitTo.Width, FitTo.Height, FitTo.Scale {

    /**
     * Renders at the SVG document's intrinsic dimensions.
     *
     * @return singleton {@link FitTo} representing original size
     */
    static FitTo original() {
        return Original.INSTANCE;
    }

    /**
     * Scales proportionally to match the given target width in pixels.
     *
     * @param width target width in pixels (must be {@code > 0})
     * @return width-constrained {@link FitTo}
     * @throws ResvgException with {@link ResvgException.ErrorCode#INVALID_OPTIONS} if {@code width <= 0}
     */
    static FitTo width(int width) {
        return new Width(width);
    }

    /**
     * Scales proportionally to match the given target height in pixels.
     *
     * @param height target height in pixels (must be {@code > 0})
     * @return height-constrained {@link FitTo}
     * @throws ResvgException with {@link ResvgException.ErrorCode#INVALID_OPTIONS} if {@code height <= 0}
     */
    static FitTo height(int height) {
        return new Height(height);
    }

    /**
     * Scales uniformly by the given multiplier (for example {@code 2.0f} for 2x Retina output).
     *
     * @param factor scale multiplier (must be finite and {@code > 0})
     * @return scale-factor {@link FitTo}
     * @throws ResvgException with {@link ResvgException.ErrorCode#INVALID_OPTIONS} if {@code factor} is not finite or {@code <= 0}
     */
    static FitTo scale(float factor) {
        return new Scale(factor);
    }

    /**
     * Renders the SVG at its intrinsic dimensions without scaling.
     */
    record Original() implements FitTo {
        static final Original INSTANCE = new Original();
    }

    /**
     * Scales the SVG proportionally to a target width in pixels.
     *
     * @param width target output width in pixels (must be {@code > 0})
     */
    record Width(int width) implements FitTo {
        /**
         * Validates that {@code width} is strictly positive.
         *
         * @throws ResvgException with {@link ResvgException.ErrorCode#INVALID_OPTIONS} if {@code width <= 0}
         */
        public Width {
            if (width <= 0) {
                throw new ResvgException(
                        ResvgException.ErrorCode.INVALID_OPTIONS,
                        "FitTo.width must be > 0, got: " + width
                );
            }
        }
    }

    /**
     * Scales the SVG proportionally to a target height in pixels.
     *
     * @param height target output height in pixels (must be {@code > 0})
     */
    record Height(int height) implements FitTo {
        /**
         * Validates that {@code height} is strictly positive.
         *
         * @throws ResvgException with {@link ResvgException.ErrorCode#INVALID_OPTIONS} if {@code height <= 0}
         */
        public Height {
            if (height <= 0) {
                throw new ResvgException(
                        ResvgException.ErrorCode.INVALID_OPTIONS,
                        "FitTo.height must be > 0, got: " + height
                );
            }
        }
    }

    /**
     * Scales the SVG uniformly by a floating-point factor.
     *
     * @param factor uniform scale multiplier (must be finite and {@code > 0})
     */
    record Scale(float factor) implements FitTo {
        /**
         * Validates that {@code factor} is finite and strictly positive.
         *
         * @throws ResvgException with {@link ResvgException.ErrorCode#INVALID_OPTIONS} if invalid
         */
        public Scale {
            if (!Float.isFinite(factor) || factor <= 0.0f) {
                throw new ResvgException(
                        ResvgException.ErrorCode.INVALID_OPTIONS,
                        "FitTo.scale must be finite and > 0, got: " + factor
                );
            }
        }
    }
}
