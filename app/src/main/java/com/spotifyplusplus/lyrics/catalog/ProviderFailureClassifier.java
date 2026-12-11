package com.spotifyplusplus.lyrics.catalog;

import com.spotifyplusplus.lyrics.catalog.CatalogSource.ProviderStatus;
import com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId;

import java.util.Locale;

/**
 * Maps terminal provider outcomes to persisted {@link ProviderStatus}. Exact-ID and search
 * misses are both durable not-found results (with different retry horizons applied by the
 * refresh policy); transport and server failures are transient; parser and protocol failures
 * are transient too — the stored adapter revision on the next success is what retires them.
 */
public final class ProviderFailureClassifier {
    private ProviderFailureClassifier() {
    }

    /** The real response code, never a code extracted from exception text. */
    public static ProviderStatus httpStatus(int statusCode) {
        return statusCode == 404 ? ProviderStatus.NOT_FOUND : ProviderStatus.TRANSIENT_ERROR;
    }

    public static ProviderStatus classify(SourceId source, String error) {
        if (error == null || error.trim().isEmpty()) return ProviderStatus.TRANSIENT_ERROR;
        String v = error.toLowerCase(Locale.ROOT);
        if (source == SourceId.SPICY_ORG) {
            return v.contains("http 404") ? ProviderStatus.NOT_FOUND : ProviderStatus.TRANSIENT_ERROR;
        }
        if (v.contains("disabled")) return ProviderStatus.DISABLED;
        // Durable absence phrases shared with LyricsFetchErrors, plus the AMLL and general
        // shapes that mean the same thing: the provider answered and has nothing.
        if (v.contains("lrclib empty") || v.contains("no lrclib result")
                || v.contains("lrclib http 404") || v.contains("cached no-result")
                || v.contains("404") || v.contains("no match") || v.contains("no result")
                || v.contains("empty") || v.contains("no lyrics")) {
            return ProviderStatus.NOT_FOUND;
        }
        return ProviderStatus.TRANSIENT_ERROR;
    }
}
