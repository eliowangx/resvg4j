package dev.rsgo.resvg4j;

import java.lang.ref.Cleaner;

/**
 * Package-private shared {@link Cleaner} acting as a safety net to reclaim native handles
 * if a caller omits {@code close()}.
 */
final class ResvgCleaner {

    static final Cleaner INSTANCE = Cleaner.create();

    private ResvgCleaner() {
    }
}
