package com.spotifyplusplus.hooks;

import android.content.Context;
import android.os.Handler;
import android.os.SystemClock;

import com.spotifyplusplus.References;
import com.spotifyplusplus.Settings;
import com.spotifyplusplus.SpotifyPlusConfig;
import com.spotifyplusplus.SpotifyTrack;
import com.spotifyplusplus.lyrics.LyricsDocument;
import com.spotifyplusplus.lyrics.catalog.AcquisitionPlanner;
import com.spotifyplusplus.lyrics.catalog.AcquisitionScope;
import com.spotifyplusplus.lyrics.catalog.CatalogAdapters;
import com.spotifyplusplus.lyrics.catalog.CatalogDecisions;
import com.spotifyplusplus.lyrics.catalog.CatalogPolicy;
import com.spotifyplusplus.lyrics.catalog.LyricsCatalog;
import com.spotifyplusplus.xposed.XpLog;

import java.util.Collections;

/**
 * Warms the lyrics for the song the player says comes next, so the track change renders from the
 * catalog instead of starting a network round on an empty screen.
 *
 * <p>The layer is deliberately small and speculative: it reads the queue head from Spotify's own
 * player state, asks the same sources the live visit would ask for that track, commits the answer
 * through the normal catalog write path, and keeps one decoded document in memory as evidence and
 * as a fallback for a visit whose catalog read missed. Nothing about it is authoritative - the
 * visit that actually plays the song still loads storage, still plans, and still ranks; a prefetch
 * that is wrong, early, or refused costs one cancelled request.
 *
 * <p>Restraint is part of the contract:
 * <ul>
 *   <li>exactly one track is speculated on, and only while the owner plays with the switch on;</li>
 *   <li>nothing is sampled, asked or committed when {@link Settings#PREFETCH_NEXT_SONG} is off, so
 *       switching it off really is the old behaviour;</li>
 *   <li>a queue change, a pause, or the switch going off abandons the request in flight;</li>
 *   <li>a failure is silent: one log line, one retry horizon, no retry storm.</li>
 * </ul>
 *
 * <p>Every line it prints starts with {@code [SpotifyPlusPrefetch]} and the switch that matters is
 * {@code prefetch hit}, printed when the song that was prefetched starts playing.
 */
final class LyricsNextSongPrefetch {
    static final String LOG_PREFIX = "[SpotifyPlusPrefetch]";
    /** The queue head is re-read this often; the poll itself runs every 200 ms. */
    static final long SAMPLE_INTERVAL_MS = 1000L;
    /** A document nothing consumed is dropped after this long rather than kept forever. */
    static final long READY_TTL_MS = 10L * 60_000L;
    /** One failed speculation per track per this window: a dead track is not re-asked. */
    static final long FAILURE_RETRY_MS = 120_000L;
    /**
     * Generation stamped on a prefetched document.
     *
     * <p>The generation is the visit's identity, not the document's: publishing stamps the visit's
     * own generation on whatever it renders. A prefetch has no visit, so it carries zero and the
     * later publish supplies the real one.
     */
    private static final int PREFETCH_GENERATION = 0;

    private final Context context;
    private final LyricsFetchCoordinator fetchCoordinator;
    private final Handler handler;

    private boolean enabled;
    /** Queue head last seen; empty when nothing is queued. */
    private String sampledUri = "";
    /** Track whose request is in flight right now. */
    private String fetchingUri = "";
    private SpotifyTrack fetchingTrack;
    private long fetchStartedAtMs;
    /** Last track that failed or had nothing to ask, with the time, to keep one failure quiet. */
    private String failedUri = "";
    private long failedAtMs;
    /** Decoded delivery waiting for the visit that plays it. */
    private String readyUri = "";
    private LyricsDocument readyDocument;
    private long readyAtMs;
    private String readyProvider = "";
    private boolean readyStored;
    private long nextSampleAtMs;

    LyricsNextSongPrefetch(Context context, LyricsFetchCoordinator fetchCoordinator, Handler handler) {
        this.context = context;
        this.fetchCoordinator = fetchCoordinator;
        this.handler = handler;
    }

    /** Records whether the layer starts armed. Reads the switch; never asks anyone for lyrics. */
    void start() {
        enabled = settingEnabled();
        log("enabled=" + enabled);
    }

    /**
     * One poll tick from the session, on the main thread.
     *
     * @param current  the track playing now, the one this layer speculates *from*
     * @param playing  whether the player is actually producing sound
     * @param settled  whether the current visit has nothing left to do; a visit still loading its
     *                 own lyrics is never made to compete with a guess
     */
    void onPoll(SpotifyTrack current, boolean playing, boolean settled) {
        if (handler == null) return;
        if (!settingEnabled()) {
            // Off means off: no sampling, no request, no commit. Abandon anything already running
            // so the switch takes effect on the next tick rather than at the end of the queue.
            if (enabled || !fetchingUri.isEmpty() || readyDocument != null) {
                enabled = false;
                abandon("disabled");
                dropReady("disabled", "");
                log("off");
            }
            return;
        }
        if (!enabled) {
            enabled = true;
            log("on");
        }
        String currentUri = current == null || current.uri == null ? "" : current.uri;
        if (currentUri.isEmpty()) {
            abandon("no-track");
            dropReady("no-track", "");
            sampledUri = "";
            return;
        }
        if (!playing) {
            // Paused: the next song is not imminent, so the speculation is abandoned rather than
            // kept warm across an open-ended pause. A document for the song already playing stays.
            abandon("paused");
            dropReady("paused", currentUri);
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (now < nextSampleAtMs) return;
        nextSampleAtMs = now + SAMPLE_INTERVAL_MS;
        SpotifyTrack next = UpcomingQueueTrack.next(References.playerStateStrong);
        String nextUri = next == null || next.uri == null ? "" : next.uri;
        if (nextUri.isEmpty() || nextUri.equals(currentUri)) {
            // Repeat-one, an episode at the head, or no queue: nothing to speculate on.
            abandon("no-queue");
            dropReady("no-queue", currentUri);
            sampledUri = "";
            return;
        }
        if (!nextUri.equals(sampledUri)) {
            sampledUri = nextUri;
            if (!nextUri.equals(fetchingUri)) abandon("queue-changed");
            if (!readyUri.isEmpty() && !readyUri.equals(nextUri) && !readyUri.equals(currentUri)) {
                dropReady("queue-changed", currentUri);
            }
            log("next uri=" + nextUri);
        }
        if (nextUri.equals(readyUri)) {
            if (now - readyAtMs > READY_TTL_MS) dropReady("expired", currentUri);
            return;
        }
        if (!fetchingUri.isEmpty() || !settled) return;
        if (nextUri.equals(failedUri) && now - failedAtMs < FAILURE_RETRY_MS) return;
        begin(next, nextUri);
    }

    /**
     * Called when a visit adopts a new track.
     *
     * <p>This is where {@code prefetch hit} is printed: the song starting is the only proof that
     * the speculation was about a song that actually played. A request still in flight counts as a
     * hit too - the visit's own fetch joins that operation instead of issuing a second one.
     */
    void onTrackAdopted(String trackUri) {
        String uri = trackUri == null ? "" : trackUri;
        if (uri.isEmpty()) {
            // No track at all: the player stopped being something to speculate for.
            abandon("no-track");
            dropReady("no-track", "");
            sampledUri = "";
            return;
        }
        long now = SystemClock.elapsedRealtime();
        if (uri.equals(fetchingUri)) {
            log("prefetch hit uri=" + uri + " mode=in-flight ageMs=" + (now - fetchStartedAtMs));
            return;
        }
        if (uri.equals(readyUri)) {
            log("prefetch hit uri=" + uri + " mode=catalog ageMs=" + (now - readyAtMs)
                    + " provider=" + readyProvider + " stored=" + readyStored);
        }
    }

    /**
     * The prefetched document for this track, handed over once.
     *
     * <p>Only used by a visit whose catalog read found nothing - the stored seat is the primary
     * hit path and outranks the memory copy. Returning the document clears the slot, so a visit
     * cannot publish the same delivery twice.
     */
    LyricsDocument takeReady(String trackUri) {
        String uri = trackUri == null ? "" : trackUri;
        if (uri.isEmpty() || readyDocument == null || !uri.equals(readyUri)) return null;
        LyricsDocument document = readyDocument;
        readyDocument = null;
        readyUri = "";
        readyProvider = "";
        readyStored = false;
        return document;
    }

    /** Frees the memory copy once a visit rendered the stored seat it came from. */
    void releaseReady(String trackUri) {
        String uri = trackUri == null ? "" : trackUri;
        if (readyDocument != null && uri.equals(readyUri)) dropReady("published", "");
    }

    /** Abandons the request in flight: the track changed, playback stopped, or the switch went off. */
    private void abandon(String reason) {
        if (fetchingUri.isEmpty()) return;
        SpotifyTrack track = fetchingTrack;
        String uri = fetchingUri;
        fetchingUri = "";
        fetchingTrack = null;
        boolean invalidated = false;
        if (track != null && fetchCoordinator != null) {
            try {
                // Drops the shared in-flight operation for this track, so it is not joined later
                // and its callbacks stop being called. The request itself is cancelled with it.
                fetchCoordinator.invalidate(track);
                invalidated = true;
            } catch (Throwable ignored) {
            }
        }
        log("cancel uri=" + uri + " reason=" + reason + " invalidated=" + invalidated);
    }

    /** Drops the queued delivery unless it belongs to {@code keepUri}. */
    private void dropReady(String reason, String keepUri) {
        if (readyDocument == null) return;
        if (keepUri != null && !keepUri.isEmpty() && keepUri.equals(readyUri)) return;
        log("drop uri=" + readyUri + " reason=" + reason);
        readyUri = "";
        readyDocument = null;
        readyProvider = "";
        readyStored = false;
    }

    private void begin(SpotifyTrack next, String nextUri) {
        fetchingUri = nextUri;
        fetchingTrack = next;
        fetchStartedAtMs = SystemClock.elapsedRealtime();
        log("start uri=" + nextUri);
        final SpotifyTrack requested = next;
        final String uri = nextUri;
        try {
            NativeRuntime.LYRICS_IO.execute(() -> {
                PlanOutcome outcome = plannedScope(requested);
                post(() -> launch(uri, requested, outcome));
            });
        } catch (Throwable planningFailed) {
            log("miss uri=" + uri + " reason=" + planningFailed.getClass().getSimpleName());
            fetchingUri = "";
            fetchingTrack = null;
            failedUri = uri;
            failedAtMs = SystemClock.elapsedRealtime();
        }
    }

    /** Starts the request once the stored state says which sources are actually due. */
    private void launch(String uri, SpotifyTrack next, PlanOutcome outcome) {
        if (!uri.equals(fetchingUri)) return;
        if (outcome == null || outcome.scope == null) {
            fetchingUri = "";
            fetchingTrack = null;
            failedUri = uri;
            failedAtMs = SystemClock.elapsedRealtime();
            log("skip uri=" + uri + " reason=" + (outcome == null ? "no-plan" : outcome.reason));
            return;
        }
        try {
            fetchCoordinator.fetchLyrics(context, next, PREFETCH_GENERATION, outcome.scope,
                    result(uri, next));
        } catch (Throwable launchFailed) {
            fetchingUri = "";
            fetchingTrack = null;
            failedUri = uri;
            failedAtMs = SystemClock.elapsedRealtime();
            log("miss uri=" + uri + " reason=" + launchFailed.getClass().getSimpleName());
        }
    }

    private NativeSpicyLyricsHook.LyricsResultCallback result(String uri, SpotifyTrack track) {
        return new NativeSpicyLyricsHook.LyricsResultCallback() {
            @Override public void onSuccess(LyricsDocument document) {
                try {
                    NativeRuntime.LYRICS_IO.execute(() -> {
                        boolean stored = false;
                        try {
                            // Same write path a live delivery takes, so the seat the visit will
                            // read is the ordinary catalog seat - nothing prefetch-specific.
                            stored = CatalogAdapters.commitDelivered(context, track, document);
                        } catch (Throwable ignored) {
                        }
                        final boolean committed = stored;
                        post(() -> acceptReady(uri, document, committed));
                    });
                } catch (Throwable schedulingFailed) {
                    post(() -> acceptReady(uri, document, false));
                }
            }

            @Override public void onError(String error) {
                post(() -> acceptMiss(uri, error));
            }
        };
    }

    private void acceptReady(String uri, LyricsDocument document, boolean stored) {
        if (!uri.equals(fetchingUri)) return;
        long startedAtMs = fetchStartedAtMs;
        long now = SystemClock.elapsedRealtime();
        fetchingUri = "";
        fetchingTrack = null;
        if (!enabled || document == null || document.lines == null || document.lines.isEmpty()) {
            failedUri = uri;
            failedAtMs = now;
            log("miss uri=" + uri + " reason=empty");
            return;
        }
        readyUri = uri;
        readyDocument = LyricsDocument.copyOf(document);
        readyAtMs = now;
        readyProvider = shortName(document.fetchSource) + "/" + shortName(document.provider);
        readyStored = stored;
        log("ready uri=" + uri + " provider=" + readyProvider + " lines=" + document.lines.size()
                + " stored=" + stored + " ms=" + (now - startedAtMs));
    }

    private void acceptMiss(String uri, String error) {
        if (!uri.equals(fetchingUri)) return;
        fetchingUri = "";
        fetchingTrack = null;
        failedUri = uri;
        failedAtMs = SystemClock.elapsedRealtime();
        log("miss uri=" + uri + " reason=" + shortName(error));
    }

    /**
     * The sources this track still needs, from its own stored state.
     *
     * <p>A track whose lyrics are already stored needs no request at all - the visit will render
     * that seat - so the answer is "nothing to ask". Read off the main thread: it is a catalog read
     * plus the same planner call the visit makes.
     */
    private PlanOutcome plannedScope(SpotifyTrack track) {
        try {
            LyricsCatalog.View view = LyricsCatalog.current(context, track, true);
            if (view != null && view.document != null
                    && view.document.lines != null && !view.document.lines.isEmpty()) {
                return new PlanOutcome(null, "already-stored");
            }
            if (view == null) {
                AcquisitionPlanner.Plan refresh =
                        AcquisitionPlanner.refreshAll(CatalogPolicy.read(context));
                if (refresh == null || !refresh.fetches() || refresh.scope == null) {
                    return new PlanOutcome(null, refresh == null ? "no-policy" : refresh.reason);
                }
                return new PlanOutcome(refresh.scope, "refresh");
            }
            CatalogPolicy policy = view.policy == null ? CatalogPolicy.read(context) : view.policy;
            AcquisitionPlanner.Plan plan = view.plan != null && view.plan.fetches()
                    ? view.plan
                    : AcquisitionPlanner.racePlan(view.state, policy,
                    CatalogDecisions.render(view.state, policy), System.currentTimeMillis(),
                    true, Collections.emptySet());
            if (plan == null || !plan.fetches() || plan.scope == null) {
                return new PlanOutcome(null, plan == null ? "no-plan" : plan.reason);
            }
            return new PlanOutcome(plan.scope, "plan");
        } catch (Throwable ignored) {
            return new PlanOutcome(null, "plan-failed");
        }
    }

    private boolean settingEnabled() {
        try {
            // Read the stored boolean directly. SpotifyPlusConfig.from() migrates two settings
            // schemas on construction, which is fine once per session and wrong five times a
            // second from a poll.
            Boolean stored = context
                    .getSharedPreferences(SpotifyPlusConfig.PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(Settings.PREFETCH_NEXT_SONG.key,
                            (Boolean) Settings.PREFETCH_NEXT_SONG.defaultValue);
            return Boolean.TRUE.equals(stored);
        } catch (Throwable unreadable) {
            return false;
        }
    }

    private void post(Runnable action) {
        try {
            handler.post(action);
        } catch (Throwable ignored) {
            // A session without a looper never drove a real player either.
        }
    }

    /** Log fields are single tokens: a provider or an error message may contain spaces. */
    private static String shortName(String value) {
        if (value == null || value.trim().isEmpty()) return "-";
        return value.trim().replace(' ', '_');
    }

    private static void log(String message) {
        XpLog.log(LOG_PREFIX + " " + message);
    }

    /** The sources to ask, or the reason there is nothing to ask. */
    private static final class PlanOutcome {
        final AcquisitionScope scope;
        final String reason;

        PlanOutcome(AcquisitionScope scope, String reason) {
            this.scope = scope;
            this.reason = reason == null ? "" : reason;
        }
    }
}
