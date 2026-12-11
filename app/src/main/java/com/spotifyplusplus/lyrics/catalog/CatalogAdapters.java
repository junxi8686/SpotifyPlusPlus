package com.spotifyplusplus.lyrics.catalog;

import android.content.Context;

import com.spotifyplusplus.SpotifyTrack;
import com.spotifyplusplus.lyrics.LyricsDocument;
import com.spotifyplusplus.lyrics.processing.LyricsDocumentProcessor;
import com.spotifyplusplus.lyrics.LyricsLine;
import com.spotifyplusplus.lyrics.catalog.CatalogSource.MatchMethod;
import com.spotifyplusplus.lyrics.catalog.CatalogSource.ProviderStatus;
import com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId;
import com.spotifyplusplus.lyrics.catalog.CatalogSource.TimingLevel;
import com.spotifyplusplus.lyrics.session.CanonicalBase;
import com.spotifyplusplus.lyrics.session.CanonicalSourceCodec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Provider outcome adapters: every source persists its own results and outcomes under its own
 * identity. Each adapter declares its query provenance (direct Spotify-ID vs title search) so
 * stored candidates carry real match metadata instead of an invented confidence.
 *
 * <p>Every call commits through {@link CatalogStore#transact}: the candidate, the source outcome,
 * and the resolved seat land together. Malformed documents (no lines, blank encoding) are refused,
 * never stored.
 */
public final class CatalogAdapters {
    /** Adapter revision per source: stored on candidates, retires parser/protocol failures. */
    public static final int APPLE_ADAPTER_REVISION = 1;
    public static final int SPOTIFY_NATIVE_ADAPTER_REVISION = 1;
    public static final int AMLL_ADAPTER_REVISION = 1;
    public static final int LRCLIB_ADAPTER_REVISION = 1;

    private CatalogAdapters() {
    }

    /** Retires only an old partial capture with identical source content and corrected metadata. */
    static boolean isPartialNativeDuplicate(CatalogCandidate old, CatalogCandidate fresh) {
        if (old.sourceId != SourceId.SPOTIFY_NATIVE || fresh.sourceId != old.sourceId
                || !old.providerItemId.equals(fresh.providerItemId)) return false;
        CanonicalSourceCodec.Record before = CanonicalSourceCodec.decode(old.normalizedDocument);
        CanonicalSourceCodec.Record after = CanonicalSourceCodec.decode(fresh.normalizedDocument);
        if (before == null || after == null) return false;
        LyricsDocument previous = before.document;
        LyricsDocument current = after.document;
        if (!previous.fetchSource.startsWith("spotify_native_model:")
                || !"spotify_native_model".equals(current.fetchSource)
                || isBlank(current.language) || "unknown".equals(current.language)) return false;
        if (isBlank(previous.language) || "unknown".equals(previous.language)) {
            previous.language = current.language;
        }
        previous.fetchSource = current.fetchSource;
        previous.selectedSource = current.selectedSource;
        previous.selectionMode = current.selectionMode;
        previous.selectionOverride = current.selectionOverride;
        // Compare the complete source projection, including provider translations and spans.
        // Different lyrics, timings, known languages, or provider metadata remain separate.
        return CanonicalSourceCodec.encode(previous, 1, "", 0, "").equals(
                CanonicalSourceCodec.encode(current, 1, "", 0, ""));
    }

    /** Fallback order among the adapters owned here: AMLL word timing before LRCLIB lines. */
    public static List<SourceId> fallbackOrder() {
        List<SourceId> order = new ArrayList<>();
        order.add(SourceId.AMLL);
        order.add(SourceId.LRCLIB);
        return Collections.unmodifiableList(order);
    }

    /** Direct Spotify-ID queries are exact mappings; title searches are strong search matches. */
    public static MatchMethod matchMethodForQuery(SourceId source, boolean exactIdQuery) {
        if (exactIdQuery && (source == SourceId.AMLL || source == SourceId.QQ
                || source == SourceId.NETEASE)) {
            return MatchMethod.EXACT_SPOTIFY_ID;
        }
        return MatchMethod.STRONG_SEARCH;
    }

    /**
     * Builds the storable candidate for a delivered document, or null when the document is
     * malformed and must not be stored. Pure and JVM-tested; storage itself is the thin
     * {@link #recordSuccess} below.
     */
    /**
     * How much longer the lyrics run than the recording does, in milliseconds; negative when they
     * stop short.
     *
     * <p>Read from the document's own last timestamp. A lyrics file that ends well past the end of
     * the track belongs to a different edit - a longer mix, a live take, a full-length album cut
     * against a trimmed single - and its lines drift against what is playing. That is a measurable
     * property of the two things being compared, not a judgement about quality.
     *
     * <p>This field used to be a hardcoded zero, so the ranking compared it and found a tie every
     * single time: two candidates from different sources were reported as equally close in length
     * regardless of what either document actually contained, and the decision fell through to the
     * enum order. The owner spotted the real difference on screen - the lyrics ran longer than the
     * song - which is exactly the comparison this is meant to make.
     *
     * <p>Zero when either side is unknown, which reads as "no objection" rather than "a perfect
     * fit"; an unmeasurable document must not be treated as a measured one.
     */
    private static long lyricsOverrunMs(SpotifyTrack track, LyricsDocument doc) {
        long trackMs = track == null ? 0L : track.duration;
        if (trackMs <= 0 || doc == null || doc.lines == null) return 0L;
        long last = 0L;
        for (LyricsLine line : doc.lines) {
            if (line == null) continue;
            long end = line.endMs > 0 ? line.endMs : line.startMs;
            if (end > last) last = end;
        }
        if (last <= 0) return 0L;
        return last - trackMs;
    }

    public static CatalogCandidate buildCandidate(SourceId source, SpotifyTrack track,
                                                  LyricsDocument doc, MatchMethod method,
                                                  String providerItemId, String rawPayload,
                                                  int adapterRevision, long fetchedAtMs) {
        if (source == null || doc == null || doc.lines.isEmpty()) return null;
        String bareId = CatalogSource.bareTrackId(track == null ? "" : track.uri);
        if (bareId.isEmpty()) return null;
        CanonicalBase base;
        try {
            base = LyricsDocumentProcessor.canonicalBaseOf(doc);
        } catch (Throwable ignored) {
            return null;
        }
        if (base == null || base.isEmpty()) return null;
        String normalized;
        try {
            normalized = CanonicalSourceCodec.encode(doc, 1, base.digest, fetchedAtMs, "");
        } catch (Throwable ignored) {
            return null;
        }
        if (normalized == null || normalized.isEmpty()) return null;
        TimingLevel timing = TimingLevel.fromDocumentType(doc.type);
        String item = providerItemId == null ? "" : providerItemId;
        String candidateId = CatalogCandidate.stableId(bareId, source, item, base.digest);
        List<String> transliteration = providerTransliteration(doc);
        boolean hasTransliteration = false;
        for (String value : transliteration) {
            if (!isBlank(value)) {
                hasTransliteration = true;
                break;
            }
        }
        // Org retention starts at acquisition, not at a later cache or catalog write.
        long originFetchedAtMs = source == SourceId.SPICY_ORG ? doc.spicyOrgFetchedAtMs : fetchedAtMs;
        return new CatalogCandidate(candidateId, bareId, source, item,
                method == null ? MatchMethod.STRONG_SEARCH : method, 0.8,
                lyricsOverrunMs(track, doc), timing, true,
                timing == TimingLevel.UNSYNCED || hasTiming(doc), hasProviderTranslation(doc),
                hasTransliteration, hasBackgroundVocals(doc), hasDuet(doc),
                !isBlank(doc.songWriters),
                base.digest, normalized,
                CatalogCodec.encodeProviderTransliteration(transliteration),
                CatalogCodec.deflate(source == SourceId.SPICY_ORG ? doc.spicyOrgRawPayload : rawPayload), CanonicalSourceCodec.SCHEMA_VERSION,
                adapterRevision, originFetchedAtMs);
    }

    /**
     * Commits a provider success: the candidate, the source outcome, and the resulting seat in one
     * catalog transaction. On commit the document is stamped with its candidate ID so the session
     * knows it is stored. Returns false when nothing was stored (malformed, rejected item, or a
     * storage failure); the caller must not treat the delivery as durable then.
     */
    public static boolean recordSuccess(Context context, SourceId source, SpotifyTrack track,
                                        LyricsDocument doc, MatchMethod method,
                                        String providerItemId, String rawPayload,
                                        int adapterRevision) {
        if (doc == null) return false;
        // Stamp before storage: a refusal or failed write must retain the adapter's exact item.
        doc.catalogDelivery = new CatalogDelivery(source, providerItemId, method, false);
        doc.catalogCandidateId = "";
        try {
            long now = System.currentTimeMillis();
            CatalogCandidate candidate = buildCandidate(source, track, doc, method, providerItemId,
                    rawPayload, adapterRevision, now);
            if (candidate == null) return false;
            CatalogPolicy policy = CatalogPolicy.read(context);
            CatalogTrack row = CatalogTrack.of(track, now);
            CatalogStore.Committed committed = CatalogStore.transact(context, candidate.trackId,
                    state -> CatalogDecisions.providerSuccess(state, policy, candidate, row, now));
            boolean stored = committed.committed && committed.change != null
                    && !committed.change.putCandidates.isEmpty();
            if (stored) {
                doc.catalogCandidateId = candidate.candidateId;
                doc.catalogDelivery = new CatalogDelivery(source, providerItemId, method, true);
                // One line per arrival, after the write, so the log shows the round progressing:
                // what landed, what it scores against everything stored so far, and whether it took
                // the seat. Progressive re-ranking is otherwise invisible until the round ends.
                CatalogDecisions.traceArrival(committed.before, policy, candidate,
                        committed.change);
            }
            return stored;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Commits a delivery no adapter stored (a response-cache replay, for instance) with provenance
     * inferred from the document. An adapter's completed attempt is never retried with inferred
     * provenance, including when storage failed or the exact provider item was rejected.
     */
    public static boolean commitDelivered(Context context, SpotifyTrack track, LyricsDocument doc) {
        if (doc == null) return false;
        if (doc.catalogDelivery != null) return doc.catalogDelivery.stored;
        if (!doc.catalogCandidateId.isEmpty()) return true;
        SourceId source = CatalogSource.inferSourceId(doc.fetchSource, doc.provider);
        if (source == null) return false;
        boolean exact = source == SourceId.SPICY_ORG || source == SourceId.APPLE || source == SourceId.SPOTIFY_NATIVE;
        String bare = CatalogSource.bareTrackId(track == null ? "" : track.uri);
        return recordSuccess(context, source, track, doc,
                exact ? MatchMethod.EXACT_SPOTIFY_ID : MatchMethod.STRONG_SEARCH,
                exact ? bare : "", "", adapterRevision(source));
    }

    /** Policy applies to every unseated delivery, even when the provider stored it successfully. */
    public static boolean isRefusedFallback(CatalogPolicy policy, CatalogState state,
                                            String bareTrackId, LyricsDocument doc) {
        if (policy == null || state == null || doc == null) return false;
        CatalogDelivery delivery = doc.catalogDelivery;
        SourceId source = delivery == null
                ? CatalogSource.inferSourceId(doc.fetchSource, doc.provider) : delivery.source;
        if (source == null) return false;
        if (!policy.enabled(source)) return true;
        if (delivery != null) {
            return state.isRejected(source, delivery.providerItemId)
                    || (!policy.karaokeOriginalLyrics
                    && delivery.matchMethod == MatchMethod.KARAOKE_SUBSTITUTION);
        }
        boolean exact = source == SourceId.SPICY_ORG || source == SourceId.APPLE || source == SourceId.SPOTIFY_NATIVE;
        String item = exact ? (bareTrackId == null ? "" : bareTrackId) : "";
        return state.isRejected(source, item);
    }

    /**
     * Storage-backed overload for the session: reads the current policy and track state.
     * Call off the main thread; both reads are plain SQLite queries.
     */
    public static boolean isRefusedFallback(Context context, SpotifyTrack track,
                                            LyricsDocument doc) {
        if (context == null || doc == null) return false;
        try {
            String bare = CatalogSource.bareTrackId(track == null ? "" : track.uri);
            return isRefusedFallback(CatalogPolicy.read(context),
                    CatalogStore.state(context, bare), bare, doc);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Commits a terminal provider failure, classified into a durable or transient outcome. */
    public static boolean recordError(Context context, SourceId source, SpotifyTrack track,
                                      String error) {
        return recordStatus(context, source, track,
                ProviderFailureClassifier.classify(source, error));
    }

    /**
     * Typed form: the status the failure chose at its origin is committed as-is. A provider that
     * answered "nothing here" and one that timed out store different states, and neither depends on
     * how the message happens to be worded.
     */
    public static boolean recordError(Context context, SourceId source, SpotifyTrack track,
                                      ProviderFailure failure) {
        return recordStatus(context, source, track,
                failure == null ? ProviderStatus.TRANSIENT_ERROR : failure.status);
    }

    private static boolean recordStatus(Context context, SourceId source, SpotifyTrack track,
                                        ProviderStatus status) {
        try {
            String bareId = CatalogSource.bareTrackId(track == null ? "" : track.uri);
            if (bareId.isEmpty() || source == null) return false;
            long now = System.currentTimeMillis();
            CatalogPolicy policy = CatalogPolicy.read(context);
            return CatalogStore.transact(context, bareId,
                    state -> CatalogDecisions.providerFailure(state, policy, source, status, now))
                    .committed;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static int adapterRevision(SourceId source) {
        if (source == null) return 0;
        switch (source) {
            case APPLE:
                return APPLE_ADAPTER_REVISION;
            case SPOTIFY_NATIVE:
                return SPOTIFY_NATIVE_ADAPTER_REVISION;
            case AMLL:
                return AMLL_ADAPTER_REVISION;
            case LRCLIB:
                return LRCLIB_ADAPTER_REVISION;
            default:
                return 1;
        }
    }

    /** Restores the provider-owned reading baseline omitted by the canonical document codec. */
    public static void applyProviderTransliteration(CatalogCandidate candidate,
                                                    LyricsDocument document) {
        if (candidate == null || document == null) return;
        List<String> values = candidate.providerTransliterationLines();
        int count = Math.min(values.size(), document.lines.size());
        for (int i = 0; i < count; i++) {
            LyricsLine line = document.lines.get(i);
            String value = values.get(i);
            if (line != null && !isBlank(value)) line.romanizedText = value;
        }
    }

    private static List<String> providerTransliteration(LyricsDocument doc) {
        List<String> out = new ArrayList<>();
        for (LyricsLine line : doc.lines) out.add(line == null ? "" : line.romanizedText);
        return Collections.unmodifiableList(out);
    }

    private static boolean hasTiming(LyricsDocument doc) {
        for (LyricsLine line : doc.lines) {
            if (line != null && (line.startMs > 0 || line.endMs > 0)) return true;
        }
        return false;
    }

    private static boolean hasProviderTranslation(LyricsDocument doc) {
        for (LyricsLine line : doc.lines) {
            if (line != null && !isBlank(line.providerTranslatedText)) return true;
        }
        return false;
    }

    private static boolean hasBackgroundVocals(LyricsDocument doc) {
        for (LyricsLine line : doc.lines) {
            if (line != null && !line.backgroundLines.isEmpty()) return true;
        }
        return false;
    }

    private static boolean hasDuet(LyricsDocument doc) {
        for (LyricsLine line : doc.lines) {
            if (line != null && line.oppositeAligned) return true;
        }
        return false;
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}

