package com.spotifyplusplus.hooks;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.spotifyplusplus.SpotifyPlusConfig;
import com.spotifyplusplus.SpotifyTrack;
import com.spotifyplusplus.Diagnostics;
import com.spotifyplusplus.lyrics.LyricsDocument;
import com.spotifyplusplus.lyrics.processing.LyricsDocumentProcessor;
import com.spotifyplusplus.lyrics.providers.LyricsFetchDiagnosticsState;
import com.spotifyplusplus.lyrics.LyricsRenderConfig;
import com.spotifyplusplus.lyrics.processing.LyricsSecondaryProcessingSession;
import com.spotifyplusplus.lyrics.processing.LyricsSecondaryProcessor;
import com.spotifyplusplus.lyrics.language.RomanizationOptions;
import com.spotifyplusplus.lyrics.session.CanonicalBase;
import com.spotifyplusplus.lyrics.session.CanonicalBaseAdoption;
import com.spotifyplusplus.lyrics.session.CanonicalSourceCache;
import com.spotifyplusplus.lyrics.session.AIPaidArtifactCache;
import com.spotifyplusplus.lyrics.session.DetectionArtifact;
import com.spotifyplusplus.lyrics.session.LyricsDetectionSession;
import com.spotifyplusplus.lyrics.session.LyricsMemoryPressure;
import com.spotifyplusplus.lyrics.providers.LyricsResponseCache;
import com.spotifyplusplus.lyrics.cache.CacheClearKind;
import com.spotifyplusplus.lyrics.cache.LyricCaches;
import com.spotifyplusplus.lyrics.session.LyricPipelineMetrics;
import com.spotifyplusplus.lyrics.session.DerivedLayerArtifact;
import com.spotifyplusplus.lyrics.session.LayerAuthority;
import com.spotifyplusplus.lyrics.session.LayerKind;
import com.spotifyplusplus.lyrics.session.LayerState;
import com.spotifyplusplus.lyrics.session.LayerStatus;
import com.spotifyplusplus.lyrics.session.LegacyDocumentComposer;
import com.spotifyplusplus.lyrics.session.LyricSession;
import com.spotifyplusplus.lyrics.session.LyricsSourcePreferences;
import com.spotifyplusplus.lyrics.session.MeaningArtifact;
import com.spotifyplusplus.lyrics.providers.NativeLyricsSource;
import com.spotifyplusplus.lyrics.catalog.AcquisitionPlanner;
import com.spotifyplusplus.lyrics.catalog.AcquisitionScope;
import com.spotifyplusplus.lyrics.catalog.CatalogAdapters;
import com.spotifyplusplus.lyrics.catalog.CatalogDecisions;
import com.spotifyplusplus.lyrics.catalog.CatalogPickerModel;
import com.spotifyplusplus.lyrics.catalog.CatalogPolicy;
import com.spotifyplusplus.lyrics.catalog.CatalogRanker;
import com.spotifyplusplus.lyrics.catalog.CatalogSource;
import com.spotifyplusplus.lyrics.catalog.CatalogState;
import com.spotifyplusplus.lyrics.catalog.CatalogStore;
import com.spotifyplusplus.lyrics.catalog.LyricsCatalog;
import com.spotifyplusplus.lyrics.ai.AiRequestStartResult;
import com.spotifyplusplus.lyrics.ai.AiSettings;


import java.util.ArrayList;
import java.util.List;

/** Spotify-main-process owner for current-track lyric fetch and shared processing state. */
final class LyricsSessionManager {
    static final long POLL_MS = 200L;
    static final long RETRY_MS = 5000L;

    interface Listener {
        void onSessionChanged(Snapshot snapshot);
        /** A null document withdraws the rendered base for this same track and generation. */
        void onDocumentChanged(Snapshot snapshot, LyricsDocument document);
    }

    interface SessionSubscription extends AutoCloseable {
        @Override void close();
    }

    interface PollingDemandLease extends AutoCloseable {
        @Override void close();
    }

    interface LyricsRequest extends AutoCloseable {
        @Override void close();
    }

    static final class Snapshot {
        final SpotifyTrack track;
        final String trackUri;
        final int generation;
        final String status;
        final boolean playing;
        final long positionMs;
        final long sampledAtMs;
        /** Spotify's effective playback rate at {@link #sampledAtMs}; 0 while paused. */
        final double playbackRate;

        Snapshot(SpotifyTrack track, String trackUri, int generation, String status,
                 boolean playing, long positionMs, long sampledAtMs, double playbackRate) {
            this.track = track;
            this.trackUri = trackUri;
            this.generation = generation;
            this.status = status;
            this.playing = playing;
            this.positionMs = positionMs;
            this.sampledAtMs = sampledAtMs;
            this.playbackRate = playbackRate;
        }
    }

    private final NativeSpicyLyricsHook hook;
    private final LyricsFetchCoordinator fetchCoordinator;
    private final Context context;
    private final Handler handler;
    private final java.util.function.LongSupplier snapshotClock;
    private final List<SubscriptionRecord> subscriptions = new ArrayList<>();
    private final List<RequestRecord> requests = new ArrayList<>();
    private final LyricsSessionPolicy policy = new LyricsSessionPolicy();
    private final LyricsSecondaryProcessingSession secondaryProcessing;
    /** Session-owned detection: one run per canonical digest, shared by both render surfaces. */
    private final LyricsDetectionSession detectionSession;
    /**
     * Speculates on the queue head so the next track renders from the catalog.
     *
     * <p>Null when the session was built for a JVM test with no host: there is no player state to
     * read and no coordinator to ask, and every call site below is guarded rather than assuming a
     * player exists.
     */
    private final LyricsNextSongPrefetch prefetch;

    private SpotifyTrack track;
    private String loadingUri = "";
    private LyricsDocument document;
    private String status = "idle";
    private long nextFetchAtMs;
    private long missingTrackSinceMs;
    private boolean started;
    /**
     * The session itself: canonical base, source identity, and per-layer state.
     *
     * <p>Authoritative for identity. {@link #document} remains the legacy projection consumers
     * still receive; the two are kept in step here, and collapsing them is the last Phase 5 step.
     */
    private LyricSession session;
    /**
     * The canonical document as adopted, before any lane wrote on it.
     *
     * <p>The composer needs something to project artifacts over, and {@link #document} is mutated
     * in place by the lanes. Keeping the pristine copy is also where this ends up: once publication
     * reads from the session, this is the base and the mutable document goes away.
     */
    private LyricsDocument canonicalSource;
    /** Candidate currently rendered; empty for a delivery the catalog could not store. */
    private String displayedCandidateId = "";
    /** Newest catalog view applied here; views read earlier on another IO thread are stale. */
    private long appliedViewSequence;
    /** Source policy the applied view was planned under; Save reconciles only on a change. */
    private CatalogPolicy loadedPolicy;
    /** This visit's next automatic fetch; null once the catalog plan settled the visit. */
    private AcquisitionPlanner.Plan pendingPlan;
    /** Demand lease kept alive while any surface waits on lyrics; see {@link #retainPoll}. */
    private PollingDemandLease pollLease;
    private int pollLeases;
    private boolean replanning;
    /** Spotify native (local, free) was already tried during this visit. */
    private boolean localTried;
    private int autoAttempts;
    /** Why the current visit shows no lyrics; answers new requests without another fetch. */
    private String noLyricsReason = "";
    /** Hard cap on automatic fetches per visit, whatever the stored outcomes say. */
    static final int MAX_AUTO_ATTEMPTS = 3;
    private String canonicalLoadingUri = "";
    /** Last completed detection for the current base, for diagnostics and status. */
    private DetectionArtifact detectionArtifact;
    /**
     * True while the initial lane start is waiting on detection.
     *
     * <p>A settings refresh that arrives before detection lands starts the lanes itself; the
     * detection completion must then only attach its rows, not start a second run.
     */
    private boolean awaitingDetection;

    LyricsSessionManager(NativeSpicyLyricsHook hook, LyricsFetchCoordinator fetchCoordinator, Context context) {
        this.hook = hook;
        this.fetchCoordinator = fetchCoordinator;
        this.handler = new Handler(Looper.getMainLooper());
        this.snapshotClock = SystemClock::elapsedRealtime;
        Context app = context.getApplicationContext();
        this.context = app != null ? app : context;
        SpotifyPlusConfig config = SpotifyPlusConfig.from(this.context);
        LyricsSecondaryProcessor processor = new LyricsSecondaryProcessor(
                this.context, NativeRuntime.HTTP, NativeRuntime.SOUND_PROCESSOR,
                NativeRuntime.SOUND_WORKERS, NativeRuntime.MEANING_WORKERS, NativeRuntime.AI_WORKERS, handler,
                NativeRuntime.GOOGLE_PROCESSING_VERSION);
        secondaryProcessing = new LyricsSecondaryProcessingSession(
                this.context, config, processor, NativeRuntime.GOOGLE_PROCESSING_VERSION,
                "[SpotifyPlusSession]");
        detectionSession = new LyricsDetectionSession(this.context, NativeRuntime.LYRICS_IO);
        prefetch = new LyricsNextSongPrefetch(this.context, fetchCoordinator, handler);
        LyricsMemoryPressure.addReclaimer(level -> detectionSession.trimMemory());
        // Start polling here rather than waiting for a demand lease.
        //
        // The poll is what adopts the track and arms the automatic search, and driving it from
        // demand meant acquisition only happened when HyperGlow, Android Auto or the source picker
        // asked - the first two default to false - so no source was ever consulted and the surface
        // showed Spotify's own captured lyrics indefinitely. Polling is cheap: one reflective track
        // read per tick, and maybeFetch() returns immediately unless the planner has a source that
        // is actually due, which its retry horizons already pace.
        schedulePoll(0L);
    }

    /**
     * Schedules the track poll on the main looper, or not at all when the session has no looper.
     *
     * <p>The dependency-injection constructor lets a caller supply its own threading seams, and a
     * session driven directly by a caller does not need a scheduled poll: it is the poll that asks
     * that caller's host for a track. Every scheduling site goes through here so the production path
     * does not assume a handler exists - scattering null checks at the call sites would leave the
     * next one forgetting it.
     */
    private void schedulePoll(long delayMs) {
        Handler target = handler;
        if (target == null) return;
        if (delayMs <= 0L) target.post(poll); else target.postDelayed(poll, delayMs);
    }

    /** Withdraws a queued poll; a session without a looper never queued one. */
    private void cancelScheduledPoll() {
        Handler target = handler;
        if (target != null) target.removeCallbacks(poll);
    }

    /** Injects runtime dependencies for JVM tests of session transitions and publication. */
    LyricsSessionManager(Context context, Handler handler,
                         LyricsSecondaryProcessingSession secondaryProcessing,
                         LyricsDetectionSession detectionSession,
                         java.util.function.LongSupplier snapshotClock) {
        this.hook = null;
        this.fetchCoordinator = null;
        this.context = context;
        this.handler = handler;
        this.secondaryProcessing = secondaryProcessing;
        this.detectionSession = detectionSession;
        this.prefetch = null;
        this.snapshotClock = snapshotClock;
    }

    void start() {
        if (started) return;
        started = true;
        if (prefetch != null) prefetch.start();
        // Native-first: a hook capture for the current track publishes without waiting for a
        // poll or a fetch retry window. Stale-track captures stay in the native memory cache;
        // generation and adoption guards below drop them from the screen.
        try {
            fetchCoordinator.nativeLyricsSource().addNativeListener(nativeCaptureListener);
        } catch (Throwable ignored) {
        }
    }

    private final NativeLyricsSource.NativeListener nativeCaptureListener = this::postNativeCapture;

    private void postNativeCapture(String trackId, LyricsDocument captured) {
        try {
            handler.post(() -> acceptNativeCapture(trackId, captured));
        } catch (Throwable ignored) {
        }
    }

    /** Commits a native capture for the current track, then publishes the seat it produces. */
    private void acceptNativeCapture(String trackId, LyricsDocument captured) {
        SpotifyTrack current = track;
        if (current == null || captured == null || trackId == null || trackId.isEmpty()) return;
        String bare = CatalogSource.bareTrackId(current.uri);
        if (bare.isEmpty() || !bare.equals(trackId)) return;
        acceptProviderResult(current, policy.trackUri(), policy.generation(), captured, null);
    }

    SessionSubscription subscribe(Listener listener) {
        if (listener == null) return () -> {};
        SubscriptionRecord record = new SubscriptionRecord(listener);
        subscriptions.add(record);
        if (!policy.trackUri().isEmpty()) {
            Snapshot snapshot = snapshot();
            listener.onSessionChanged(snapshot);
            // A resumed surface is a new subscriber. Replay the same composed projection used by
            // normal publications; the mutable legacy document no longer carries lane artifacts.
            // Sending it raw drops AI/Google Meaning while deterministic/local Sound can survive,
            // which presents as translation disappearing after fullscreen exit.
            if (document != null) {
                listener.onDocumentChanged(snapshot, publishedProjection(document));
            }
        }
        return record;
    }

    PollingDemandLease acquirePollingDemand() {
        if (policy.acquirePollingDemand()) schedulePoll(0L);
        return new DemandRecord();
    }

    LyricsRequest requestLyrics(SpotifyTrack requestedTrack,
                                NativeSpicyLyricsHook.LyricsResultCallback callback) {
        if (callback == null) return () -> {};
        if (requestedTrack == null || requestedTrack.uri == null || requestedTrack.uri.isEmpty()) {
            callback.onError("Missing Spotify track");
            return () -> {};
        }
        // A surface is asking for lyrics, so the session's poll has a reason to run.
        //
        // Automatic acquisition is driven by that poll, and the poll only runs while something
        // holds a demand lease. The only holders were the source picker, HyperGlow and Android
        // Auto - both of the latter default to false - so requesting lyrics never started the poll,
        // maybeFetch() was never reached, and the search across QQ Music, NetEase, LRCLIB and AMLL
        // never ran. The surface was left showing Spotify's own captured lyrics, which arrive
        // through the capture hooks and need no poll at all.
        adoptTrack(requestedTrack);
        if (document != null) {
            callback.onSuccess(publishedProjection(document));
            // Serving what is on screen is not a reason to stop looking. Spotify's own captured
            // lyrics land here first, and returning without arming the fetch is what left a
            // line-timed Traditional document on screen while QQ Music and NetEase held word-timed
            // Simplified ones. The surface keeps a lease while it is up, so it is taken here and
            // handed back by the returned handle.
            retainPoll();
            maybeFetch();
            return this::releasePollIfIdle;
        }
        if ("no_lyrics".equals(status) && canonicalLoadingUri.isEmpty()
                && !policy.trackUri().equals(loadingUri)
                && (pendingPlan == null || !pendingPlan.fetches())) {
            // The visit already settled without lyrics; a new surface gets the same answer.
            callback.onError(noLyricsReason);
            return () -> {};
        }
        RequestRecord request = new RequestRecord(policy.generation(), callback);
        requests.add(request);
        // Balanced by RequestRecord.close(), which releases once the last request is gone.
        retainPoll();
        maybeFetch();
        return request;
    }

    private final Runnable poll = new Runnable() {
        @Override public void run() {
            // Deliberately not gated on polling demand.
            //
            // The poll is what adopts the track and arms the automatic search, and demand used to
            // gate it - but demand is only taken by HyperGlow, Android Auto and the source picker,
            // and the first two default to false. So watching lyrics never drove acquisition at
            // all: no source was ever asked, and the surface was left showing Spotify's own
            // captured lyrics, which arrive through the capture hooks and need no poll.
            // State notifications still follow demand; the acquisition does not.
            try {
                SpotifyTrack current = hook.getCurrentTrackSafely();
                if (current == null || current.uri == null || current.uri.isEmpty()) {
                    if (!policy.trackUri().isEmpty()) {
                        long now = SystemClock.elapsedRealtime();
                        if (missingTrackSinceMs == 0L) missingTrackSinceMs = now;
                        if (now - missingTrackSinceMs >= 1000L) clearCurrent();
                    }
                } else {
                    missingTrackSinceMs = 0L;
                    adoptTrack(current);
                    boolean playing = hook.isPlayerActuallyPlaying();
                    if (policy.hasPollingDemand()) {
                        long position = hook.readBestMeasuredProgressMs(current, playing);
                        notifyState(new Snapshot(current, policy.trackUri(), policy.generation(),
                                status, playing, position, SystemClock.elapsedRealtime(),
                                hook.readEffectivePlaybackRate(playing)));
                    }
                    maybeFetch();
                    // Speculation is driven from the same tick that adopts and fetches, so it
                    // starts at most one poll after the track does and stops as soon as playback
                    // does. The session's own work always comes first: a visit still loading its
                    // lyrics reports unfinished and the prefetch layer stays quiet.
                    if (prefetch != null) {
                        prefetch.onPoll(current, playing, prefetchSettled());
                    }
                }
            } catch (Throwable ignored) {
                // Spotify player internals are version-fragile. Keep session polling alive.
            } finally {
                schedulePoll(POLL_MS);
            }
        }
    };

    private void adoptTrack(SpotifyTrack next) {
        String uri = next == null || next.uri == null ? "" : next.uri;
        if (!policy.adoptTrack(uri)) {
            track = next;
            return;
        }
        track = next;
        loadingUri = "";
        document = null;
        canonicalSource = null;
        status = uri.isEmpty() ? "idle" : "loading";
        nextFetchAtMs = 0L;
        missingTrackSinceMs = 0L;
        session = null;
        displayedCandidateId = "";
        pendingPlan = null;
        replanning = false;
        localTried = false;
        autoAttempts = 0;
        noLyricsReason = "";
        canonicalLoadingUri = "";
        detectionArtifact = null;
        awaitingDetection = false;
        cancelRequests();
        // Abort the previous track's derived work rather than just ignoring its callbacks.
        secondaryProcessing.cancelActive();
        detectionSession.cancelActive();
        notifyState(snapshot());
        loadCanonicalBase(uri, policy.generation());
        // The song that was speculated on is starting right here: this is where a hit is reported,
        // and where an in-flight speculation for some other song is abandoned.
        if (prefetch != null) prefetch.onTrackAdopted(uri);
    }

    /**
     * Catalog-first entry point. The stored seat renders before any derived processing and without
     * a source request; the acquisition plan read from the same committed state then decides
     * whether any provider is asked during this visit.
     */
    private void loadCanonicalBase(String requestedUri, int requestedGeneration) {
        if (requestedUri.isEmpty() || requestedUri.equals(canonicalLoadingUri)) return;
        canonicalLoadingUri = requestedUri;
        final SpotifyTrack requestedTrack = track;
        final long startedAtMs = SystemClock.elapsedRealtime();
        NativeRuntime.LYRICS_IO.execute(() -> {
            LyricsCatalog.View view = null;
            try {
                probeNativeLyrics(requestedTrack);
                view = LyricsCatalog.load(context, requestedTrack, true);
                finalizeSeat(view);
            } catch (Throwable t) {
                // An unreadable record must never strand the session: the fetch path still runs.
                view = null;
            }
            final LyricsCatalog.View loaded = view;
            handler.post(() -> acceptCatalogLoad(requestedTrack, requestedUri, requestedGeneration,
                    loaded, startedAtMs));
        });
    }

    /**
     * A local hit commits immediately. A miss asks Spotify's own lyrics client for this
     * track; only its confirmed absence records NOT_FOUND. Manual pins never move.
     * Globally disabled Spotify stays untouched except for an explicit picker check.
     */
    private void probeNativeLyrics(SpotifyTrack track) {
        if (track == null || context == null || fetchCoordinator == null) return;
        try {
            if (!CatalogPolicy.read(context).enabled(CatalogSource.SourceId.SPOTIFY_NATIVE)) {
                return;
            }
            LyricsDocument nativeDoc =
                    fetchCoordinator.nativeLyricsSource().getNativeLyricsDocument(track);
            if (nativeDoc != null && nativeDoc.lines != null && !nativeDoc.lines.isEmpty()) {
                CatalogAdapters.recordSuccess(context, CatalogSource.SourceId.SPOTIFY_NATIVE,
                        track, nativeDoc, CatalogSource.MatchMethod.EXACT_SPOTIFY_ID,
                        com.spotifyplusplus.lyrics.LyricUtils.trackIdFromUri(
                                track == null ? "" : track.uri),
                        "", CatalogAdapters.SPOTIFY_NATIVE_ADAPTER_REVISION);
            } else {
                // Spotify's player may never mount its lyrics surface during a fullscreen
                // track change. Ask its authenticated lyrics client for this track directly.
                fetchCoordinator.nativeLyricsSource().requestNativeLyrics(track, (result, error) -> {
                    if (result == null && "Spotify has no lyrics for this track".equals(error)) {
                        CatalogAdapters.recordError(context, CatalogSource.SourceId.SPOTIFY_NATIVE,
                                track, error);
                    }
                });
            }
        } catch (Throwable ignored) {
        }
    }

    /** Reproduces exactly what a fresh parse produces for a stored seat document. */
    private void finalizeSeat(LyricsCatalog.View view) {
        if (view == null || view.document == null) return;
        LyricsDocumentProcessor.finalizeParsedDocument(context, view.document,
                NativeRuntime.GOOGLE_PROCESSING_VERSION);
    }

    private void acceptCatalogLoad(SpotifyTrack requestedTrack, String requestedUri,
                                   int requestedGeneration, LyricsCatalog.View view,
                                   long startedAtMs) {
        if (!requestedUri.equals(canonicalLoadingUri)) return;
        canonicalLoadingUri = "";
        if (!policy.accepts(requestedGeneration, requestedUri)) {
            LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.STALE_RESULT_REJECTED);
            return;
        }
        if (view != null && !applyView(view)) {
            // A delivery (a native capture, usually) committed and published while this load was
            // reading; plan from the newer state instead of this snapshot.
            replan();
            return;
        }
        if (view != null && view.document != null
                && publishSeat(requestedTrack, requestedUri, requestedGeneration, view.document,
                view.sourceRevision)) {
            // The stored seat is the prefetched delivery, rendered. Its memory copy has done its
            // job and is released rather than held as a second answer for the same track.
            if (prefetch != null) prefetch.releaseReady(requestedUri);
            LyricsFetchDiagnosticsState.recordCached(view.document);
            LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.CACHED_ORIGINAL_RENDER);
            LyricPipelineMetrics.record(LyricPipelineMetrics.Timing.CACHED_ORIGINAL_RENDER,
                    SystemClock.elapsedRealtime() - startedAtMs);
        }
        schedule(view, false);
        if (document == null && (pendingPlan == null || !pendingPlan.fetches())) {
            // Nothing stored renders and the plan asks nobody now: answer waiting surfaces.
            reportNoLyrics(requestedGeneration, view == null ? "Lyrics unavailable"
                    : settledReason(view.plan));
        }
        maybeFetch();
    }

    private void reportNoLyrics(int requestedGeneration, String reason) {
        status = "no_lyrics";
        noLyricsReason = reason == null ? "Lyrics unavailable" : reason;
        for (RequestRecord request : takeRequests(requestedGeneration)) {
            request.callback.onError(reason);
        }
        notifyState(snapshot());
    }

    /**
     * Row text for the source picker, resolved against the live UI language.
     *
     * <p>The picker rows are built off the UI thread, so the strings are resolved here and handed
     * to a model that stays a pure function. The language owner is process-wide, so this is a
     * lookup rather than a rebuild.
     */
    private static com.spotifyplusplus.lyrics.catalog.CatalogPickerModel.Text pickerText(Context context) {
        try {
            return com.spotifyplusplus.ui.UiLanguage
                    .strings(context, SpotifyPlusConfig.from(context)
                            .get(com.spotifyplusplus.Settings.UI_LANGUAGE))::get;
        } catch (Throwable ignored) {
            return com.spotifyplusplus.lyrics.catalog.CatalogPickerModel.Text.RAW;
        }
    }

    private static String settledReason(AcquisitionPlanner.Plan plan) {
        if (plan != null && "all-sources-disabled".equals(plan.reason)) {
            return "All lyric sources disabled";
        }
        // "cached no-result" classifies as a durable miss, so surfaces stop re-asking.
        return "Lyrics unavailable (cached no-result)";
    }

    /** Drops catalog views read before one already applied: IO threads can post out of order. */
    private boolean applyView(LyricsCatalog.View view) {
        if (view == null || view.sequence < appliedViewSequence) return false;
        appliedViewSequence = view.sequence;
        loadedPolicy = view.policy;
        return true;
    }

    /**
     * Arms this visit's next automatic fetch from a catalog plan. After an attempt, a source that
     * is still due waits the transient base delay, so an outcome no adapter recorded cannot loop.
     * Tracks without a catalog identity (episodes, local files) get one attempt; the repository
     * reports why they have no lyrics.
     */
    private void schedule(LyricsCatalog.View view, boolean afterAttempt) {
        long now = SystemClock.elapsedRealtime();
        if (view == null) {
            pendingPlan = afterAttempt || localTried ? null
                    : AcquisitionPlanner.refreshAll(CatalogPolicy.read(context));
            nextFetchAtMs = now;
            return;
        }
        AcquisitionPlanner.Plan plan = view.plan;
        if (plan.fetches()) {
            // The planner proposes one source per round, which made the owner wait for the sum of
            // every provider and let a slow Spotify/NetEase turn hold back the word-timed answer
            // from QQ Music. Re-plan the same state as a race over every source that is due right
            // now - same eligibility rules, same retry horizons - so one round asks them all and
            // the fastest answer lands first. Falls back to the single-source plan when only one
            // source is due, which keeps the walking behaviour for retries.
            AcquisitionPlanner.Plan racing = AcquisitionPlanner.racePlan(
                    view.state, view.policy, CatalogDecisions.render(view.state, view.policy),
                    System.currentTimeMillis(), !localTried, java.util.Collections.emptySet());
            pendingPlan = racing != null && racing.fetches() ? racing : plan;
            nextFetchAtMs = afterAttempt ? now + AcquisitionPlanner.TRANSIENT_BASE_RETRY_MS : now;
        } else if (plan.retryAtMs > 0L) {
            // Nothing is due yet: re-plan from stored state once the earliest source is.
            pendingPlan = plan;
            nextFetchAtMs = now + Math.max(0L, plan.retryAtMs - System.currentTimeMillis());
        } else {
            pendingPlan = null;
        }
    }

    private void clearCurrent() {
        adoptTrack(null);
    }

    private void maybeFetch() {
        // A visit that opens on a prefetched delivery publishes it instead of asking anyone. The
        // stored seat the same speculation committed is normally what renders; this covers the
        // visit whose catalog read missed while the memory copy still holds the delivery.
        if (prefetch != null && consumePrefetchedDelivery()) return;
        if (track == null || policy.trackUri().isEmpty()
                || policy.trackUri().equals(loadingUri)
                // The stored seat may still resolve; never race it to the network.
                || !canonicalLoadingUri.isEmpty()
                // The plan settled this visit: no source is due.
                || pendingPlan == null
                || SystemClock.elapsedRealtime() < nextFetchAtMs) return;
        if (!pendingPlan.fetches()) {
            replan();
            return;
        }
        if (autoAttempts >= MAX_AUTO_ATTEMPTS) {
            pendingPlan = null;
            return;
        }
        final AcquisitionScope scope = pendingPlan.scope;
        final AcquisitionPlanner.Plan launched = pendingPlan;
        final SpotifyTrack requestedTrack = track;
        final String requestedUri = policy.trackUri();
        final int requestedGeneration = policy.generation();
        pendingPlan = null;
        autoAttempts++;
        localTried = true;
        loadingUri = requestedUri;
        LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.SOURCE_FETCH_CALL);
        if (document == null) {
            status = "loading";
            notifyState(snapshot());
        }
        try {
            fetchAutomaticSources(requestedTrack, requestedUri, requestedGeneration, scope);
        } catch (Throwable launchFailed) {
            // A fetch that never starts must not keep the fetch gate armed: that strands the
            // session on stale rows with every later maybeFetch declining to run.
            NativeSpicyLyricsHook.dbg("maybeFetch",
                    "fetch launch failed: " + launchFailed.getClass().getSimpleName());
            loadingUri = "";
            pendingPlan = launched;
            nextFetchAtMs = SystemClock.elapsedRealtime() + RETRY_MS;
        }
    }

    /**
     * Publishes the prefetched delivery for this visit, if there is one and nothing outranks it.
     *
     * <p>Only a visit with an empty screen qualifies: anything on screen came from the catalog and
     * needs no help, and an in-flight read or request must finish before a memory copy is used, or
     * the same track would render twice from two different answers.
     */
    private boolean consumePrefetchedDelivery() {
        if (document != null || track == null || policy.trackUri().isEmpty()
                || !canonicalLoadingUri.isEmpty() || !loadingUri.isEmpty()) return false;
        LyricsDocument prefetched = prefetch.takeReady(policy.trackUri());
        if (prefetched == null) return false;
        acceptProviderResult(track, policy.trackUri(), policy.generation(), prefetched, null);
        return true;
    }

    /**
     * True once this visit has nothing left to do - which is when a guess at the next song is
     * allowed to compete for the network. A visit that is still acquiring, replanning, or
     * processing has the player's attention; the queue can wait a round.
     */
    private boolean prefetchSettled() {
        if (document == null && !"no_lyrics".equals(status)) return false;
        return loadingUri.isEmpty() && canonicalLoadingUri.isEmpty() && !replanning
                && (pendingPlan == null || !pendingPlan.fetches());
    }

    /** Auto asks every due configured source; the catalog ranks their stored results. */
    private void fetchAutomaticSources(SpotifyTrack requestedTrack, String requestedUri,
                                       int requestedGeneration, AcquisitionScope scope) {
        if (scope.sourceOrderMode) {
            fetchCoordinator.fetchLyrics(context, requestedTrack, requestedGeneration, scope,
                    automaticResult(requestedTrack, requestedUri, requestedGeneration));
            return;
        }
        java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(scope.sources.size());
        java.util.concurrent.atomic.AtomicBoolean delivered =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        NativeSpicyLyricsHook.LyricsResultCallback result =
                new NativeSpicyLyricsHook.LyricsResultCallback() {
                    @Override public void onSuccess(LyricsDocument document) {
                        delivered.set(true);
                        acceptProviderResult(requestedTrack, requestedUri, requestedGeneration,
                                document, null);
                        remaining.decrementAndGet();
                    }

                    @Override public void onError(String error) {
                        if (remaining.decrementAndGet() == 0 && !delivered.get()) {
                            handler.post(() -> acceptError(requestedTrack, requestedUri,
                                    requestedGeneration, error));
                        }
                    }
                };
        for (CatalogSource.SourceId source : scope.sources) {
            fetchCoordinator.fetchCatalogSource(context, requestedTrack, requestedGeneration,
                    source, result);
        }
    }

    private NativeSpicyLyricsHook.LyricsResultCallback automaticResult(
            SpotifyTrack requestedTrack, String requestedUri, int requestedGeneration) {
        return new NativeSpicyLyricsHook.LyricsResultCallback() {
            @Override public void onSuccess(LyricsDocument result) {
                acceptProviderResult(requestedTrack, requestedUri, requestedGeneration,
                        result, null);
            }

            @Override public void onError(String error) {
                handler.post(() -> acceptError(requestedTrack, requestedUri,
                        requestedGeneration, error));
            }
        };
    }

    /** Re-reads the stored state once a held-back source becomes due, then plans again. */
    private void replan() {
        if (replanning || track == null) return;
        replanning = true;
        final SpotifyTrack requestedTrack = track;
        final String requestedUri = policy.trackUri();
        final int requestedGeneration = policy.generation();
        final boolean includeLocal = !localTried;
        NativeRuntime.LYRICS_IO.execute(() -> {
            LyricsCatalog.View view = null;
            try {
                view = LyricsCatalog.current(context, requestedTrack, includeLocal);
            } catch (Throwable ignored) {
            }
            final LyricsCatalog.View planned = view;
            handler.post(() -> {
                replanning = false;
                if (!policy.accepts(requestedGeneration, requestedUri)) return;
                if (planned == null) {
                    pendingPlan = null;
                    return;
                }
                schedule(planned, false);
                maybeFetch();
            });
        });
    }

    /**
     * Publishes the catalog seat. The catalog already decided it, so there is no quality gate
     * here: a manual pick, an Auto upgrade, and a restart all render exactly what the seat names.
     * Canonical identity still decides invalidation: an equal digest keeps every derived artifact.
     *
     * @return false when nothing changed on screen (same candidate, stale track, or empty rows)
     */
    private boolean publishSeat(SpotifyTrack requestedTrack, String requestedUri,
                                int requestedGeneration, LyricsDocument result, int sourceRevision) {
        if (result == null || result.lines.isEmpty()) return false;
        if (!policy.accepts(requestedGeneration, requestedUri)) {
            LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.STALE_RESULT_REJECTED);
            return false;
        }
        String candidateId = result.catalogCandidateId == null ? "" : result.catalogCandidateId;
        if (document != null && !candidateId.isEmpty() && candidateId.equals(displayedCandidateId)) {
            return false;
        }
        displayedCandidateId = candidateId;
        CanonicalBase incoming = CanonicalBase.fromDocument(requestedUri, result);
        CanonicalBaseAdoption.Outcome outcome = CanonicalBaseAdoption.evaluate(
                session != null, session == null ? "" : session.identity.canonicalDigest,
                incoming.digest);
        if (outcome == CanonicalBaseAdoption.Outcome.UNCHANGED && document != null) {
            // Another candidate with identical canonical content: publish its provider metadata
            // but keep the source revision, the queued detection, the document object the active
            // lanes and the pending detection callback own, and every digest-bound derived artifact.
            refreshEqualSource(result);
            status = "ready";
            syncDocumentLayerFlags();
            notifyDocument(snapshot(), document);
            return true;
        }
        // withReplacedBase increments the source revision and drops artifacts tied to the old
        // digest, which is the whole invalidation axis for a source change.
        session = session == null
                ? LyricSession.of(incoming, requestedGeneration, sourceRevision)
                : session.withReplacedBase(incoming);
        document = result;
        canonicalSource = LyricsDocument.copyOf(result);
        status = "ready";
        LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.FRESH_SOURCE_ACQUIRED);
        if (outcome == CanonicalBaseAdoption.Outcome.REPLACE) {
            LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.SOURCE_REPLACED);
        }
        Snapshot snapshot = snapshot();
        for (RequestRecord request : takeRequests(requestedGeneration)) {
            request.callback.onSuccess(LyricsDocument.copyOf(result));
        }
        notifyDocument(snapshot, result);
        startDetection(requestedTrack, result, requestedGeneration);
        return true;
    }

    /**
     * Refreshes the provider metadata of an equal-canonical delivery without retiring the detection
     * or the derived lanes that already own this canonical input.
     *
     * <p>An equal digest means the same canonical publication, so nothing digest-bound is
     * invalidated: the source revision, the queued detection, the lane completions and the
     * artifacts all stand. What can change is what the provider said about it - origin, contributor
     * credit, writers, the catalog candidate - and the lines' provider-supplied auxiliary text, so
     * those are refreshed. They are refreshed <em>in place</em>: a detection run started before this
     * delivery captured the document object as its input, and replacing the object would leave that
     * callback applying its rows to a document nobody renders while the gate it holds stays shut.
     */
    private void refreshEqualSource(LyricsDocument result) {
        canonicalSource = LyricsDocument.copyOf(result);
        if (document == null) {
            document = canonicalSource;
            return;
        }
        document.trackId = canonicalSource.trackId;
        document.provider = canonicalSource.provider;
        document.songWriters = canonicalSource.songWriters;
        document.type = canonicalSource.type;
        document.language = canonicalSource.language;
        document.fetchSource = canonicalSource.fetchSource;
        document.spicyOrgSource = canonicalSource.spicyOrgSource;
        document.spicyOrgUploader = canonicalSource.spicyOrgUploader;
        document.spicyOrgUploaderUrl = canonicalSource.spicyOrgUploaderUrl;
        document.spicyOrgMaker = canonicalSource.spicyOrgMaker;
        document.spicyOrgMakerUrl = canonicalSource.spicyOrgMakerUrl;
        document.spicyOrgRawPayload = canonicalSource.spicyOrgRawPayload;
        document.spicyOrgFetchedAtMs = canonicalSource.spicyOrgFetchedAtMs;
        document.selectedSource = canonicalSource.selectedSource;
        document.selectionMode = canonicalSource.selectionMode;
        document.selectionOverride = canonicalSource.selectionOverride;
        document.catalogCandidateId = canonicalSource.catalogCandidateId;
        document.catalogDelivery = canonicalSource.catalogDelivery;
        document.spicyPackedPayload = canonicalSource.spicyPackedPayload;
        document.spicyEnvelopeNoticePresent = canonicalSource.spicyEnvelopeNoticePresent;
        document.spicyQueryStatus = canonicalSource.spicyQueryStatus;
        document.spicyFormat = canonicalSource.spicyFormat;
        document.spicyPoisoned = canonicalSource.spicyPoisoned;
        document.spicyQualityReason = canonicalSource.spicyQualityReason;
        document.durationMs = canonicalSource.durationMs;
        document.startTimeMs = canonicalSource.startTimeMs;
        document.generation = canonicalSource.generation;
        document.processingVersion = canonicalSource.processingVersion;
        document.detectedChinese = canonicalSource.detectedChinese;
        document.detectedScripts.clear();
        document.detectedScripts.addAll(canonicalSource.detectedScripts);
        // Lanes already own worker copies of the old lines. Future refreshes read the new provider
        // baseline, including a provider translation or reading that arrived with this response.
        document.lines.clear();
        for (com.spotifyplusplus.lyrics.LyricsLine line : canonicalSource.lines) {
            document.lines.add(com.spotifyplusplus.lyrics.LyricsLine.copyOf(line));
        }
        document.appliedLines.clear();
        // Display-only state (character form, AI provenance, pending flags) is deliberately not
        // copied: it describes what is on screen rather than what the provider said.
        if (detectionArtifact != null && session != null
                && session.base.digest.equals(detectionArtifact.canonicalDigest)) {
            applyDetection(session.base, detectionArtifact, document);
            applyDetection(session.base, detectionArtifact, canonicalSource);
        }
    }

    /**
     * Provider deliveries are outcomes, not display decisions. Each is committed to the catalog
     * (adapters stamp what they stored; anything else is committed here), then the seat is re-read
     * and published only when it changed. A manual pin therefore never moves, and callback order
     * cannot flip an equal-ranked incumbent.
     */
    private void acceptProviderResult(SpotifyTrack requestedTrack, String requestedUri,
                                      int requestedGeneration, LyricsDocument result,
                                      LyricsHost.CatalogActionCallback callback) {
        if (result == null || result.lines.isEmpty()) {
            // An empty success is a failed fetch, not a document.
            handler.post(() -> {
                acceptError(requestedTrack, requestedUri, requestedGeneration, "empty result");
                completeCatalogAction(callback, false, "No lyrics returned");
            });
            return;
        }
        NativeRuntime.LYRICS_IO.execute(() -> {
            boolean stored = false;
            LyricsCatalog.View view = null;
            try {
                stored = CatalogAdapters.commitDelivered(context, requestedTrack, result);
                view = LyricsCatalog.current(context, requestedTrack, false);
                finalizeSeat(view);
            } catch (Throwable error) {
                NativeSpicyLyricsHook.dbg("acceptProviderResult",
                        "catalog commit failed: " + error.getClass().getSimpleName());
            }
            final boolean durable = stored;
            final LyricsCatalog.View seated = view;
            // A stored delivery may still be ineligible for Auto. Preserve the adapter's
            // provenance and judge fallback against the same state as the seat.
            final boolean refused = seated == null
                    ? CatalogAdapters.isRefusedFallback(context, requestedTrack, result)
                    : CatalogAdapters.isRefusedFallback(seated.policy, seated.state,
                            seated.trackId, result);
            handler.post(() -> acceptProviderView(requestedTrack, requestedUri,
                    requestedGeneration, result, callback, durable, seated, refused));
        });
    }

    /** Applies provider completion only while its catalog snapshot is still current. */
    void acceptProviderView(SpotifyTrack requestedTrack, String requestedUri,
                            int requestedGeneration, LyricsDocument result,
                            LyricsHost.CatalogActionCallback callback, boolean durable,
                            LyricsCatalog.View seated, boolean refused) {
        if (!policy.accepts(requestedGeneration, requestedUri)) {
            LyricPipelineMetrics.increment(
                    LyricPipelineMetrics.Counter.STALE_RESULT_REJECTED);
            completeCatalogAction(callback, false, "Track changed");
            return;
        }
        if (seated != null && !applyView(seated)) {
            completeCatalogAction(callback, durable || document != null, "Source checked; newer state retained");
            return;
        }
        if (requestedUri.equals(loadingUri)) loadingUri = "";
        if (seated != null && seated.document != null) {
            publishSeat(requestedTrack, requestedUri, requestedGeneration,
                    seated.document, seated.sourceRevision);
        } else if (document == null && !refused) {
            // Nothing renders from the catalog (a failed write, or a source Auto may not
            // use): show the delivery for this visit without claiming it is stored.
            publishSeat(requestedTrack, requestedUri, requestedGeneration, result, 1);
        } else if (document == null) {
            acceptError(requestedTrack, requestedUri, requestedGeneration,
                    "Source not eligible for this track");
        }
        completeCatalogAction(callback, durable || document != null,
                durable ? "Source checked"
                        : refused ? "Source not used" : "Source checked; not saved");
    }

    // --- Catalog source-picker operations ---
    //
    // Every op is one catalog command: selecting stored data makes zero requests, and every render
    // publishes the committed seat so Sound/Meaning invalidation and all surfaces stay consistent.
    // Results post back to the handler thread.

    /** Picker rows for the current track, resolved off-thread and posted back. */
    void pickerRows(LyricsHost.CatalogPickerRowsCallback callback) {
        String uri = policy.trackUri();
        if (callback == null) return;
        if (track == null || uri.isEmpty()) {
            handler.post(() -> callback.onRows(uri, java.util.Collections.emptyList()));
            return;
        }
        NativeRuntime.LYRICS_IO.execute(() -> {
            try {
                String bare = CatalogSource.bareTrackId(uri);
                CatalogState state = CatalogStore.state(context, bare);
                CatalogPolicy sources = CatalogPolicy.read(context);
                CatalogRanker.Resolution auto = state.candidates.isEmpty() ? null
                        : CatalogDecisions.autoResolution(state, sources);
                java.util.List<CatalogPickerModel.Row> rows = CatalogPickerModel.build(
                        state.candidates, state.statuses(), state.selection, auto, sources,
                        pickerText(context));
                long trackBytes = bare.isEmpty() ? 0L
                        : CatalogStore.payloadBytesForTrack(context, bare);
                java.util.List<CatalogPickerModel.Row> displayed = new java.util.ArrayList<>();
                for (CatalogPickerModel.Row row : rows) {
                    displayed.add(row.kind == CatalogPickerModel.RowKind.ACTION_DELETE_TRACK
                            ? row.withSubtitle(pickerText(context).get("picker_row_clear_size",
                                    "%1$s stored on device")
                                    .replace("%1$s",
                                            com.spotifyplusplus.lyrics.catalog.CatalogStorage
                                                    .formatBytes(trackBytes)))
                            : row);
                }
                handler.post(() -> {
                    try {
                        callback.onRows(uri, java.util.Collections.unmodifiableList(displayed));
                    } catch (Throwable ignored) {
                    }
                });
            } catch (Throwable ignored) {
                handler.post(() -> callback.onRows(uri, java.util.Collections.emptyList()));
            }
        });
    }

    String catalogTrackUri() {
        return policy.trackUri();
    }

    /** The acquisition fetch owns {@code loadingUri} from launch until its outcome is accepted. */
    boolean catalogFetchInFlight() {
        return !loadingUri.isEmpty() && loadingUri.equals(policy.trackUri());
    }

    /** Pins one stored candidate as this track's manual selection and renders it. */
    void selectCatalogCandidate(String candidateId, LyricsHost.CatalogActionCallback callback) {
        if (candidateId == null || candidateId.isEmpty()) {
            completeCatalogAction(callback, false, "No current track or candidate");
            return;
        }
        runCatalogCommand(LyricsCatalog.select(candidateId), callback, "Source selected");
    }

    /** Drops the manual pin and re-elects the automatic winner from stored candidates. */
    void resetCatalogToAuto(LyricsHost.CatalogActionCallback callback) {
        runCatalogCommand(LyricsCatalog.resetAuto(), callback, "Source selected");
    }

    /** Rejects a wrong match: that provider item is removed and refused from now on. */
    void rejectCatalogCandidate(String candidateId, LyricsHost.CatalogActionCallback callback) {
        if (candidateId == null || candidateId.isEmpty()) {
            completeCatalogAction(callback, false, "Missing candidate");
            return;
        }
        runCatalogCommand(LyricsCatalog.reject(candidateId), callback, "Rejected match");
    }

    /** Deletes one saved candidate; a deleted pin returns the track to Auto in the same commit. */
    void removeCatalogCandidate(String candidateId, LyricsHost.CatalogActionCallback callback) {
        if (candidateId == null || candidateId.isEmpty()) {
            completeCatalogAction(callback, false, "Missing candidate");
            return;
        }
        runCatalogCommand(LyricsCatalog.remove(candidateId), callback,
                "Removed saved candidate");
    }

    /**
     * Runs one user command as one catalog transaction, then publishes the committed seat. When
     * the command leaves nothing to render, the track re-enters acquisition from the new state.
     */
    private void runCatalogCommand(LyricsCatalog.Command command,
                                   LyricsHost.CatalogActionCallback callback, String success) {
        SpotifyTrack current = track;
        String uri = policy.trackUri();
        int generation = policy.generation();
        if (current == null || uri.isEmpty()) {
            completeCatalogAction(callback, false, "No current track");
            return;
        }
        NativeRuntime.LYRICS_IO.execute(() -> {
            LyricsCatalog.View view = null;
            try {
                view = LyricsCatalog.command(context, current, command);
                finalizeSeat(view);
            } catch (Throwable error) {
                NativeSpicyLyricsHook.dbg("runCatalogCommand",
                        "failed: " + error.getClass().getSimpleName());
            }
            final LyricsCatalog.View committed = view;
            handler.post(() -> {
                if (committed == null || !committed.durable) {
                    completeCatalogAction(callback, false, commandFailure(committed));
                    return;
                }
                if (!policy.accepts(generation, uri)) {
                    completeCatalogAction(callback, true, success);
                    return;
                }
                if (committed.document != null) {
                    if (applyView(committed)) {
                        publishSeat(current, uri, generation, committed.document,
                                committed.sourceRevision);
                    }
                } else {
                    clearCurrent();
                    adoptTrack(current);
                }
                completeCatalogAction(callback, true, success);
            });
        });
    }

    /**
     * The owner's own TTML file for the current track: parsed off the main thread, then committed
     * and pinned in one transaction. A file that is not usable lyrics reports the parser's own
     * reason and writes nothing, so a failed import never leaves a half-stored row behind.
     */
    void importLocalTtml(java.io.File file, LyricsHost.CatalogActionCallback callback) {
        SpotifyTrack current = track;
        if (current == null || file == null) {
            completeCatalogAction(callback, false, "No current track");
            return;
        }
        NativeRuntime.LYRICS_IO.execute(() -> {
            com.spotifyplusplus.lyrics.catalog.CatalogCandidate candidate = null;
            String failure = "";
            try (java.io.InputStream in = new java.io.FileInputStream(file)) {
                candidate = com.spotifyplusplus.lyrics.providers.LocalLyricsImport.read(
                        current, in, System.currentTimeMillis());
                // Stored data has to survive the catalog's own read path: a candidate that cannot
                // be decoded back into a render document would be committed and then show nothing,
                // so it is refused here, before anything is written.
                if (candidate != null && LyricsCatalog.decode(candidate) == null) {
                    candidate = null;
                    failure = "TTML has no usable lyrics";
                }
            } catch (Throwable error) {
                failure = error.getMessage() == null ? "Could not read TTML file" : error.getMessage();
            }
            final com.spotifyplusplus.lyrics.catalog.CatalogCandidate parsed = candidate;
            final String reason = failure;
            handler.post(() -> {
                try {
                    if (parsed == null) {
                        completeCatalogAction(callback, false, reason);
                        return;
                    }
                    runCatalogCommand(LyricsCatalog.importLocal(parsed), callback,
                            "Imported lyrics");
                } catch (Throwable error) {
                    completeCatalogAction(callback, false, "Could not import lyrics");
                }
            });
        });
    }

    private static String commandFailure(LyricsCatalog.View view) {
        if (view == null) return "Unsupported track";
        switch (view.outcome) {
            case "missing-candidate":
                return "Saved source is unavailable";
            case "storage-failed":
                return "Could not save source selection";
            default:
                return view.outcome.isEmpty() ? "Could not save source selection" : view.outcome;
        }
    }

    /** Explicit per-source check. The selected row never falls through to another provider. */
    void refreshCatalogSource(CatalogSource.SourceId source,
                              LyricsHost.CatalogActionCallback callback) {
        if (source == CatalogSource.SourceId.LOCAL) {
            // Imported lyrics have no provider to ask: the row opens a file picker instead, so a
            // check would only report a failure for a source that cannot answer at all.
            completeCatalogAction(callback, false, "Local lyrics are imported, not fetched");
            return;
        }
        SpotifyTrack current = track;
        String uri = policy.trackUri();
        if ((current == null || uri.isEmpty()) && source != null) {
            // The picker is opened from a surface that may still be rendering a document this
            // session delivered earlier, while the session's adopted track is empty: playback
            // metadata is briefly unavailable and the poll clears it (clearCurrent). The surface
            // asks about what is playing now, so re-adopt the live track rather than refusing
            // every source with "No current track or source" - which made every row revert to
            // "tap to check" and left checked-and-failed indistinguishable from never checked.
            SpotifyTrack live = null;
            try {
                live = hook.getCurrentTrackSafely();
            } catch (Throwable ignored) {
                // Spotify player internals are version-fragile; fall through to the refusal.
            }
            if (live != null && live.uri != null && !live.uri.isEmpty()) {
                adoptTrack(live);
                current = track;
                uri = policy.trackUri();
            }
        }
        // Read after re-adoption: a generation taken before it would make acceptProviderResult
        // reject the result as stale and the check would silently do nothing. The final copies
        // exist because the result callback is an inner class and the re-adoption above is
        // conditional - the captured values must be the ones this call actually asked about.
        final SpotifyTrack requestedTrack = current;
        final String requestedUri = uri;
        final int generation = policy.generation();
        if (requestedTrack == null || requestedUri.isEmpty() || source == null) {
            completeCatalogAction(callback, false, "No current track or source");
            return;
        }
        try {
            fetchCoordinator.fetchCatalogSource(context, requestedTrack, generation, source,
                    new NativeSpicyLyricsHook.LyricsResultCallback() {
                        @Override public void onSuccess(LyricsDocument result) {
                            acceptProviderResult(requestedTrack, requestedUri, generation, result, callback);
                        }

                        @Override public void onError(String error) {
                            // F9: the strict source already recorded its terminal outcome.
                            // Recording here counted provider-owned failures twice and told
                            // nothing new about the retry policy.
                            completeCatalogAction(callback, false, error);
                        }
                    });
        } catch (Throwable t) {
            completeCatalogAction(callback, false, t.getMessage());
        }
    }

    /** Explicitly checks every enabled source, in preference order. */
    void refreshAllCatalogSourcesInOrder(LyricsHost.CatalogActionCallback callback) {
        SpotifyTrack current = track;
        String uri = policy.trackUri();
        int generation = policy.generation();
        if (current == null || uri.isEmpty()) {
            completeCatalogAction(callback, false, "No current track");
            return;
        }
        java.util.List<CatalogSource.SourceId> sources =
                CatalogPolicy.read(context).enabledOrder;
        if (sources.isEmpty()) {
            completeCatalogAction(callback, false, "All lyric sources disabled");
            return;
        }
        checkCatalogSourcesInOrder(sources, 0, uri, generation, 0, callback);
    }

    private void checkCatalogSourcesInOrder(java.util.List<CatalogSource.SourceId> sources,
            int index, String uri, int generation, int found,
            LyricsHost.CatalogActionCallback callback) {
        if (!policy.accepts(generation, uri)) {
            completeCatalogAction(callback, false, "Track changed");
            return;
        }
        if (index == sources.size()) {
            completeCatalogAction(callback, true,
                    "Checked " + sources.size() + " sources; " + found + " available");
            return;
        }
        CatalogSource.SourceId source = sources.get(index);
        if (callback != null) callback.onProgress("Checking "
                + CatalogPickerModel.displaySource(source) + " (" + (index + 1)
                + "/" + sources.size() + ")");
        refreshCatalogSource(source, (success, detail) -> {
            if (callback != null) callback.onProgress(
                    CatalogPickerModel.displaySource(source) + ": "
                            + (success ? "Available" : (detail == null ? "Failed" : detail)));
            checkCatalogSourcesInOrder(sources, index + 1, uri, generation,
                    found + (success ? 1 : 0), callback);
        });
    }

    /** Runs both explicit-check adapters; each commits and the seat decides what renders. */
    void checkOtherCatalogSources(LyricsHost.CatalogActionCallback callback) {
        if (track == null || policy.trackUri().isEmpty()) {
            completeCatalogAction(callback, false, "No current track");
            return;
        }
        java.util.concurrent.atomic.AtomicInteger remaining =
                new java.util.concurrent.atomic.AtomicInteger(2);
        java.util.concurrent.atomic.AtomicBoolean anySuccess =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        LyricsHost.CatalogActionCallback one = (success, detail) -> {
            if (success) anySuccess.set(true);
            if (remaining.decrementAndGet() == 0) {
                completeCatalogAction(callback, anySuccess.get(),
                        anySuccess.get() ? "Other sources checked" : detail);
            }
        };
        refreshCatalogSource(CatalogSource.SourceId.QQ, one);
        refreshCatalogSource(CatalogSource.SourceId.NETEASE, one);
    }

    /**
     * Deletes every saved row for the current track, including the public release's record and
     * per-track override it would otherwise re-import, then re-enters the miss flow.
     */
    void deleteCatalogTrack(LyricsHost.CatalogActionCallback callback) {
        SpotifyTrack current = track;
        String uri = policy.trackUri();
        int generation = policy.generation();
        if (current == null || uri.isEmpty()) {
            completeCatalogAction(callback, false, "No current track");
            return;
        }
        NativeRuntime.LYRICS_IO.execute(() -> {
            boolean deleted = false;
            try {
                String bare = CatalogSource.bareTrackId(uri);
                if (!bare.isEmpty()) {
                    deleted = CatalogStore.deleteTrack(context, bare) >= 0L;
                    CanonicalSourceCache.remove(context, uri);
                    LyricsSourcePreferences.setTrackOverride(context, bare,
                            (LyricsSourcePreferences.Source) null);
                }
            } catch (Throwable ignored) {
            }
            final boolean ok = deleted;
            handler.post(() -> {
                if (ok && policy.accepts(generation, uri)) {
                    clearCurrent();
                    adoptTrack(current);
                }
                completeCatalogAction(callback, ok,
                        ok ? "Deleted saved lyrics" : "Could not delete saved lyrics");
            });
        });
    }

    /**
     * Settings Save: when the source policy changed, re-seat the current track from stored
     * candidates immediately and plan acquisition under the new policy. No request is made for
     * a seat that already satisfies it.
     */
    void reconcileSources() {
        if (track == null || policy.trackUri().isEmpty() || !canonicalLoadingUri.isEmpty()) return;
        if (CatalogPolicy.read(context).equals(loadedPolicy)) return;
        final SpotifyTrack requestedTrack = track;
        final String requestedUri = policy.trackUri();
        final int requestedGeneration = policy.generation();
        final boolean includeLocal = !localTried;
        NativeRuntime.LYRICS_IO.execute(() -> {
            LyricsCatalog.View view = null;
            try {
                view = LyricsCatalog.load(context, requestedTrack, includeLocal);
                finalizeSeat(view);
            } catch (Throwable ignored) {
            }
            final LyricsCatalog.View reconciled = view;
            handler.post(() -> {
                if (reconciled == null || !policy.accepts(requestedGeneration, requestedUri)
                        || !applyView(reconciled)) {
                    return;
                }
                autoAttempts = 0;
                schedule(reconciled, false);
                LyricsSessionSeatTransition.Action action = LyricsSessionSeatTransition.reconcile(
                        document != null, reconciled.document != null, pendingPlan != null);
                if (action == LyricsSessionSeatTransition.Action.PUBLISH_SEAT) {
                    publishSeat(requestedTrack, requestedUri, requestedGeneration,
                            reconciled.document, reconciled.sourceRevision);
                } else if (action == LyricsSessionSeatTransition.Action.RETIRE_LOADING
                        || action == LyricsSessionSeatTransition.Action.RETIRE_NO_LYRICS) {
                    retireDisplayedBase(action == LyricsSessionSeatTransition.Action.RETIRE_LOADING,
                            requestedGeneration, settledReason(reconciled.plan));
                }
                maybeFetch();
            });
        });
    }

    /** Withdraws an ineligible Auto base while keeping the current track and generation alive. */
    private void retireDisplayedBase(boolean acquisitionPlanned, int requestedGeneration,
                                     String settledReason) {
        document = null;
        canonicalSource = null;
        session = null;
        displayedCandidateId = "";
        detectionArtifact = null;
        awaitingDetection = false;
        secondaryProcessing.cancelActive();
        detectionSession.cancelActive();
        status = acquisitionPlanned ? "loading" : "no_lyrics";
        noLyricsReason = acquisitionPlanned ? ""
                : settledReason == null ? "Lyrics unavailable" : settledReason;
        Snapshot retired = snapshot();
        notifyDocument(retired, null);
        if (!acquisitionPlanned) {
            for (RequestRecord request : takeRequests(requestedGeneration)) {
                request.callback.onError(noLyricsReason);
            }
        }
        notifyState(retired);
    }

    private void completeCatalogAction(LyricsHost.CatalogActionCallback callback,
                                       boolean success, String detail) {
        if (callback == null) return;
        handler.post(() -> {
            try {
                callback.onComplete(success, detail == null ? "" : detail);
            } catch (Throwable error) {
                Diagnostics.warn("LyricsSessionManager", "catalogActionCallback", error);
            }
        });
    }

    /**
     * An automatic fetch ended without a delivery. Adapters already committed each source's
     * outcome, so the next attempt (if any) is planned from stored state. A failed optional
     * refresh never replaces a rendered base with an error state.
     */
    private void acceptError(SpotifyTrack requestedTrack, String requestedUri,
                             int requestedGeneration, String error) {
        if (!policy.accepts(requestedGeneration, requestedUri)) return;
        if (requestedUri.equals(loadingUri)) loadingUri = "";
        planAfterAttempt(requestedTrack, requestedUri, requestedGeneration);
        if (!LyricsSessionSeatTransition.fetchFailureNeedsNoLyrics(document != null)) return;
        reportNoLyrics(requestedGeneration, error);
    }

    private void planAfterAttempt(SpotifyTrack requestedTrack, String requestedUri,
                                  int requestedGeneration) {
        NativeRuntime.LYRICS_IO.execute(() -> {
            LyricsCatalog.View view = null;
            try {
                view = LyricsCatalog.current(context, requestedTrack, false);
            } catch (Throwable ignored) {
            }
            final LyricsCatalog.View planned = view;
            handler.post(() -> {
                if (!policy.accepts(requestedGeneration, requestedUri)) return;
                // Another attempt may already be armed or running; never double-book one.
                if (pendingPlan != null || requestedUri.equals(loadingUri)) return;
                schedule(planned, true);
            });
        });
    }

    /**
     * Re-runs one derived layer for the current track after its settings changed.
     *
     * <p>Render surfaces call this instead of owning a provider run: the session is the only
     * scheduler, so a settings change costs one run no matter how many surfaces are open.
     */
    void refreshLayer(com.spotifyplusplus.lyrics.session.LayerKind layer) {
        if (track == null || document == null || policy.trackUri().isEmpty()) return;
        // A user-initiated refresh must not wait on detection; the completion only attaches rows.
        awaitingDetection = false;
        if (layer == com.spotifyplusplus.lyrics.session.LayerKind.MEANING) {
            LyricsDocumentProcessor.resetMeaningLayer(context, document);
        } else {
            LyricsDocumentProcessor.resetSoundLayer(context, document);
        }
        // Drop what the layer was showing as well. Publication composes from the session, so a
        // retained artifact would keep the old output on screen through the refresh.
        if (session != null) session = session.withLayer(layer, LayerState.absent(layer));
        // Do not publish the cleared intermediate state: surfaces would flash empty readings or
        // translations before the lane refills them. Publication happens on layer completion, and
        // a layer with no work still completes, so turning a layer off still reaches every surface.
        startSharedProcessing(track, document, policy.generation(),
                java.util.Collections.emptySet(), java.util.EnumSet.of(layer));
    }

    /**
     * Explicit model action. Keeps the displayed artifact while the paid/reuse run settles.
     *
     * @return one stable reason for acceptance or refusal
     */
    AiRequestStartResult requestAiLayer(LayerKind layer) {
        if (layer == null || track == null || document == null || policy.trackUri().isEmpty()) {
            return AiRequestStartResult.INVALID_CONTEXT;
        }
        if (!new AiSettings(context).isConfigured()) {
            return AiRequestStartResult.NOT_CONFIGURED;
        }
        if (session != null) {
            LayerState layerState = session.layer(layer);
            if (layerState.status == LayerStatus.PROCESSING
                    && layerState.authority == LayerAuthority.AI) {
                return AiRequestStartResult.ALREADY_IN_FLIGHT;
            }
        }
        awaitingDetection = false;
        if (layer == LayerKind.MEANING) {
            LyricsDocumentProcessor.resetMeaningLayer(context, document);
        } else {
            LyricsDocumentProcessor.resetSoundLayer(context, document);
        }
        return startSharedProcessing(track, document, policy.generation(),
                java.util.EnumSet.of(layer), java.util.EnumSet.of(layer)).contains(layer)
                ? AiRequestStartResult.STARTED : AiRequestStartResult.NOTHING_TO_DO;
    }

    /** Drops the accepted AI overlay and republishes the canonical baseline only. */
    void restoreLayer(LayerKind layer) {
        if (layer == null || document == null || session == null) return;
        // Layer-scoped: the sibling lane keeps its run, so it still completes (or stays
        // explicitly retryable) instead of stranding in PROCESSING with its work cancelled.
        secondaryProcessing.cancelLayer(layer);
        LayerState restored = LayerState.absent(layer);
        if (layer == LayerKind.MEANING
                && session.meaning.artifact instanceof MeaningArtifact) {
            MeaningArtifact baseline = ((MeaningArtifact) session.meaning.artifact).googleBaseline();
            if (baseline != null) {
                restored = restored.withArtifact(LayerStatus.READY, baseline, "");
            }
        }
        session = session.withLayer(layer, restored);
        // Keep the processing input identity: the sibling lane still addresses this document.
        // notifyDocument composes the restored layer from session state for every subscriber.
        syncDocumentLayerFlags();
        notifyDocument(snapshot(), document);
    }

    /**
     * Clears a user-selected cache as one live-session transaction.
     *
     * <p>Retiring the lanes before deleting storage prevents an already-running completion from
     * immediately writing the stale artifact back. Derived clears then reset and re-run that layer
     * so every mounted surface receives the newly computed result. A lyrics-response clear drops
     * only the current track's cached response and canonical source, then reloads that track
     * from providers; the rest of the cached library is left intact.
     */
    void clearCache(CacheClearKind kind) {
        if (kind == null) return;
        switch (kind) {
            case TRANSLATION:
                secondaryProcessing.cancelLayer(LayerKind.MEANING);
                LyricCaches.clearGoogle(context);
                LyricCaches.clearMeaningArtifacts(context);
                AIPaidArtifactCache.clearLayer(context, LayerKind.MEANING);
                refreshLayer(LayerKind.MEANING);
                break;
            case TRANSLITERATION:
                secondaryProcessing.cancelLayer(LayerKind.SOUND);
                LyricCaches.clearSoundArtifacts(context);
                AIPaidArtifactCache.clearLayer(context, LayerKind.SOUND);
                refreshLayer(LayerKind.SOUND);
                break;
            case AI:
                secondaryProcessing.cancelActive();
                AIPaidArtifactCache.clear(context);
                if (session != null) {
                    session = session.withLayer(LayerKind.MEANING, LayerState.absent(LayerKind.MEANING));
                    session = session.withLayer(LayerKind.SOUND, LayerState.absent(LayerKind.SOUND));
                }
                if (document != null) {
                    document = canonicalSource == null ? LyricsDocument.copyOf(document)
                            : LegacyDocumentComposer.compose(canonicalSource, session);
                    notifyDocument(snapshot(), document);
                }
                break;
            case LYRICS_RESPONSE:
                secondaryProcessing.cancelActive();
                // Transport cache only: saved song data in the catalog is never a cache.
                String currentUri = policy.trackUri();
                if (!currentUri.isEmpty()) {
                    LyricsResponseCache.remove(context,
                            com.spotifyplusplus.lyrics.LyricUtils.trackIdFromUri(currentUri));
                }
                reloadCurrentSource();
                break;
        }
    }

    /**
     * Owner-requested reload: every automatic source is asked again regardless of stored
     * outcomes. The rendered seat stays until a commit elects a different one.
     */
    private void reloadCurrentSource() {
        if (track == null || policy.trackUri().isEmpty()) return;
        fetchCoordinator.invalidate(track);
        loadingUri = "";
        // An explicit reload bypasses the error backoff: the owner just asked for this track now.
        nextFetchAtMs = 0L;
        autoAttempts = 0;
        pendingPlan = AcquisitionPlanner.refreshAll(CatalogPolicy.read(context));
        if (document == null) {
            status = "loading";
            notifyState(snapshot());
        }
        maybeFetch();
    }

    /** Read at use time, not construction: settings can change while a session is alive. */
    private LyricsRenderConfig renderConfig() {
        return LyricsRenderConfig.read(context, SpotifyPlusConfig.from(context));
    }

    private static RomanizationOptions romanizationOptions(LyricsRenderConfig config) {
        return new RomanizationOptions(config.defaultChineseMode, config.koreanMode,
                config.chineseTones, config.defaultCyrillicMode, config.cyrillicKeepSigns);
    }

    /**
     * Runs shared detection, then starts both derived lanes.
     *
     * <p>The canonical base is published immediately; detection fills per-row results from the
     * durable artifact (or the detector for missing rows), persists the merged record, and only
     * then do Sound and Meaning start. A cached artifact makes this one prefs read, so a cached
     * track never enters the detector and never repeats Japanese analysis.
     */
    private void startDetection(SpotifyTrack requestedTrack, LyricsDocument snapshot,
                                int requestedGeneration) {
        if (session == null || session.base.isEmpty()) {
            startSharedProcessing(requestedTrack, snapshot, requestedGeneration);
            return;
        }
        final CanonicalBase base = session.base;
        final LyricsDocument requestedDocument = snapshot;
        final String requestedUri = requestedTrack == null ? "" : requestedTrack.uri;
        awaitingDetection = true;
        detectionSession.start(base, providerTextsOf(snapshot), requestedGeneration,
                (candidateBase, candidateGeneration) -> candidateGeneration == policy.generation()
                        && requestedUri.equals(policy.trackUri())
                        && session != null && session.base.digest.equals(candidateBase.digest),
                (finishedBase, artifact) -> {
                    detectionArtifact = artifact;
                    applyDetection(finishedBase, artifact, requestedDocument);
                    applyDetection(finishedBase, artifact, canonicalSource);
                    // Provider translations resolve only against detection of their own text, so
                    // they are applied once that auxiliary detection exists, not before.
                    LyricsDocumentProcessor.reapplyProviderTranslations(context, requestedDocument);
                    LyricsDocumentProcessor.reapplyProviderTranslations(context, canonicalSource);
                    if (awaitingDetection && requestedDocument == document
                            && requestedGeneration == policy.generation()
                            && requestedUri.equals(policy.trackUri())) {
                        awaitingDetection = false;
                        LyricsDocumentProcessor.recomputePendingFlags(context, requestedDocument);
                        startSharedProcessing(requestedTrack, requestedDocument, requestedGeneration);
                    }
                });
    }

    /** Provider-translation strings on a document, for auxiliary detection. */
    private static java.util.List<String> providerTextsOf(LyricsDocument doc) {
        java.util.List<String> out = new ArrayList<>();
        if (doc == null || doc.lines == null) return out;
        for (com.spotifyplusplus.lyrics.LyricsLine line : doc.lines) {
            if (line == null) continue;
            if (!com.spotifyplusplus.lyrics.LyricUtils.isBlank(line.providerTranslatedText)) {
                out.add(line.providerTranslatedText);
            }
            if (line.backgroundLines == null) continue;
            for (com.spotifyplusplus.lyrics.BackgroundLine background : line.backgroundLines) {
                if (background != null
                        && !com.spotifyplusplus.lyrics.LyricUtils.isBlank(background.providerTranslatedText)) {
                    out.add(background.providerTranslatedText);
                }
            }
        }
        return out;
    }

    /** Attaches artifact rows to document lines by canonical row ID; a missing row stays undetected. */
    private static void applyDetection(CanonicalBase base, DetectionArtifact artifact,
                                       LyricsDocument target) {
        if (base == null || artifact == null || target == null) return;
        for (com.spotifyplusplus.lyrics.session.CanonicalRow row : base.rows) {
            if (row == null || row.index < 0 || row.index >= target.lines.size()) continue;
            com.spotifyplusplus.lyrics.LyricsLine line = target.lines.get(row.index);
            if (line != null) line.detection = artifact.result(row.rowId);
        }
    }

    private void startSharedProcessing(SpotifyTrack requestedTrack, LyricsDocument snapshot,
                                       int requestedGeneration) {
        startSharedProcessing(requestedTrack, snapshot, requestedGeneration,
                java.util.Collections.<LayerKind>emptySet());
    }

    private java.util.Set<LayerKind> startSharedProcessing(
            SpotifyTrack requestedTrack, LyricsDocument snapshot, int requestedGeneration,
            java.util.Set<LayerKind> explicitAiRequests) {
        return startSharedProcessing(requestedTrack, snapshot, requestedGeneration,
                explicitAiRequests, java.util.EnumSet.allOf(LayerKind.class));
    }

    private java.util.Set<LayerKind> startSharedProcessing(
            SpotifyTrack requestedTrack, LyricsDocument snapshot, int requestedGeneration,
            java.util.Set<LayerKind> explicitAiRequests,
            java.util.Set<LayerKind> requestedLayers) {
        LyricsRenderConfig config = renderConfig();
        com.spotifyplusplus.lyrics.session.SoundArtifact displayedSound = session != null
                && session.sound.artifact instanceof com.spotifyplusplus.lyrics.session.SoundArtifact
                ? (com.spotifyplusplus.lyrics.session.SoundArtifact) session.sound.artifact : null;
        java.util.Set<LayerKind> started = secondaryProcessing.start(snapshot.trackId, requestedGeneration, snapshot,
                config.transliterationEnabled, romanizationOptions(config),
                displayedSound,
                explicitAiRequests,
                (id, callbackGeneration, callbackSnapshot) -> callbackGeneration == policy.generation()
                        && callbackSnapshot == document
                        && requestedTrack.uri.equals(policy.trackUri()),
                new LyricsSecondaryProcessingSession.Callback() {
                    @Override public void status(String message) {}
                    @Override public void rerender(LayerKind layer, DerivedLayerArtifact partial,
                                                   LyricsDocument processed, String message) {
                        foldLayerDelta(layer, partial, processed, requestedGeneration);
                        publishProcessed(processed, requestedGeneration);
                    }
                    @Override public void progress(LyricsDocument processed, String message) {}
                    @Override public void complete(LayerKind layer, DerivedLayerArtifact artifact,
                                                   com.spotifyplusplus.lyrics.session.LayerFailure failure,
                                                   LyricsDocument processed, String message, int changed) {
                        adoptLayerArtifact(layer, artifact, failure, processed, requestedGeneration);
                        publishProcessed(processed, requestedGeneration);
                    }
                }, requestedLayers);
        markLanesRunning(started, snapshot, config, explicitAiRequests);
        // The initial document was published before the asynchronous lanes were started. Publish
        // the processing transition too, otherwise surfaces never see the pending state and their
        // chip indicators remain idle for the entire AI/network request.
        if (!started.isEmpty()) publishProcessed(snapshot, requestedGeneration);
        return started;
    }

    /**
     * Marks the layers whose lanes actually began work as running.
     *
     * <p>A completion callback cannot express this: a layer with nothing to do also completes. The
     * distinction is what the surfaces' progress indicators read, and having it on the session is
     * what lets publication stop reading flags off the mutable document.
     */
    private void markLanesRunning(java.util.Set<LayerKind> started, LyricsDocument snapshot,
                                  LyricsRenderConfig config,
                                  java.util.Set<LayerKind> explicitAiRequests) {
        if (session == null || started.isEmpty()) return;
        com.spotifyplusplus.lyrics.ai.AiSettings aiSettings =
                new com.spotifyplusplus.lyrics.ai.AiSettings(context);
        for (LayerKind layer : started) {
            LayerState state = session.layer(layer);
            boolean explicitAi = explicitAiRequests != null && explicitAiRequests.contains(layer);
            boolean automaticAi = aiSettings.canRequest() && (layer == LayerKind.SOUND
                    ? aiSettings.pronunciationAutomatic() : aiSettings.translationAutomatic());
            session = session.withLayer(layer, state.processing(
                    explicitAi || automaticAi ? LayerAuthority.AI
                            : layer == LayerKind.SOUND
                            ? LayerAuthority.DETERMINISTIC : LayerAuthority.MACHINE,
                    layer == LayerKind.SOUND
                            ? LyricsDocumentProcessor.currentSoundConfigId(context, snapshot)
                            : LyricsDocumentProcessor.meaningConfigId(context),
                    "", ""));
        }
    }

    /**
     * Lands a lane's artifact on the session's layer state.
     *
     * <p>The document still carries the same values to consumers, so this changes nothing visible.
     * What it changes is where the truth lives: the session now holds each layer's artifact,
     * provenance, and status, which is what publication will read from once the callback is
     * replaced by the event stream. Composing the session back over the canonical document must
     * reproduce what the lanes wrote, so the two are compared and any divergence is counted.
     */
    private void adoptLayerArtifact(LayerKind layer, DerivedLayerArtifact artifact,
                                    com.spotifyplusplus.lyrics.session.LayerFailure failure,
                                    LyricsDocument processed, int requestedGeneration) {
        if (session == null || processed != document || requestedGeneration != policy.generation()) return;
        LayerState state = session.layer(layer);
        session = session.withLayer(layer, state.settled(artifact, failure));
        syncDocumentLayerFlags();
    }

    /** Folds a lane's partial output in while it keeps working, leaving the layer running. */
    private void foldLayerDelta(LayerKind layer, DerivedLayerArtifact partial,
                                LyricsDocument processed, int requestedGeneration) {
        if (session == null || partial == null || processed != document
                || requestedGeneration != policy.generation()) {
            return;
        }
        session = session.withLayer(layer, session.layer(layer).withDelta(partial, LayerStatus.PROCESSING));
        syncDocumentLayerFlags();
    }

    /**
     * Keeps the legacy document's layer flags true to the session.
     *
     * <p>The lanes no longer write to the document, but they still read these flags to decide
     * whether they have work — so a Meaning-only refresh must not look like the Sound layer is
     * outstanding again. The session owns them now; the document is a projection target.
     */
    private void syncDocumentLayerFlags() {
        if (document == null || session == null) return;
        document.romanizationPending = session.sound.status == LayerStatus.PROCESSING;
        document.translationPending = session.meaning.status == LayerStatus.PROCESSING;
        document.processingPending = document.romanizationPending || document.translationPending;
        document.includesRomanization = session.sound.artifact != null && !session.sound.artifact.isEmpty();
        document.includesTranslation = session.meaning.artifact != null && !session.meaning.artifact.isEmpty();
    }

    private void publishProcessed(LyricsDocument processed, int requestedGeneration) {
        if (processed != document || requestedGeneration != policy.generation()) return;
        notifyDocument(snapshot(), processed);
    }

    private Snapshot snapshot() {
        boolean playing = track != null && hook.isPlayerActuallyPlaying();
        long position = track == null ? 0L : hook.readBestMeasuredProgressMs(track, playing);
        return new Snapshot(track, policy.trackUri(), policy.generation(), status, playing, position,
                snapshotClock.getAsLong(), track == null ? 0d : hook.readEffectivePlaybackRate(playing));
    }

    private void notifyState(Snapshot snapshot) {
        for (SubscriptionRecord record : new ArrayList<>(subscriptions)) {
            if (record.lifetime.isActive()) record.listener.onSessionChanged(snapshot);
        }
    }

    private void notifyDocument(Snapshot snapshot, LyricsDocument value) {
        LyricsDocument published = publishedProjection(value);
        for (SubscriptionRecord record : new ArrayList<>(subscriptions)) {
            if (record.lifetime.isActive()) {
                record.listener.onDocumentChanged(snapshot, LyricsDocument.copyOf(published));
            }
        }
    }

    /**
     * What subscribers receive: derived text composed from the session's artifacts over the
     * canonical document, rather than read off the document the lanes wrote on.
     *
     * <p>Always returns a document the caller owns. The composer already builds a fresh projection,
     * so the common path costs one document instead of a compose plus a defensive copy; only the
     * fallback path copies. The fallback below returns the raw document if composition ever throws
     * — that would publish original lyrics without readings or translations, which is degraded but
     * honest, and {@code COMPOSED_PROJECTION_MISMATCH} records it.
     */
    private LyricsDocument publishedProjection(LyricsDocument value) {
        if (value == null) return null;
        if (session == null || canonicalSource == null) return LyricsDocument.copyOf(value);
        try {
            LyricsDocument composed = LegacyDocumentComposer.compose(canonicalSource, session);
            if (composed == null || composed.lines.size() != value.lines.size()) {
                return LyricsDocument.copyOf(value);
            }
            return composed;
        } catch (Throwable t) {
            LyricPipelineMetrics.increment(LyricPipelineMetrics.Counter.COMPOSED_PROJECTION_MISMATCH);
            return LyricsDocument.copyOf(value);
        }
    }

    private List<RequestRecord> takeRequests(int generation) {
        List<RequestRecord> pending = new ArrayList<>();
        for (RequestRecord request : new ArrayList<>(requests)) {
            if (request.lifetime.isActive() && request.generation == generation
                    && request.lifetime.consume()) {
                requests.remove(request);
                pending.add(request);
            }
        }
        return pending;
    }

    private void cancelRequests() {
        for (RequestRecord request : new ArrayList<>(requests)) request.close();
    }

    private final class SubscriptionRecord implements SessionSubscription {
        final Listener listener;
        final LyricsSessionLifecycle.HandleState lifetime =
                new LyricsSessionLifecycle.HandleState();

        SubscriptionRecord(Listener listener) {
            this.listener = listener;
        }

        @Override public void close() {
            if (!lifetime.close()) return;
            subscriptions.remove(this);
        }
    }

    private final class DemandRecord implements PollingDemandLease {
        final LyricsSessionLifecycle.HandleState lifetime =
                new LyricsSessionLifecycle.HandleState();

        @Override public void close() {
            if (!lifetime.close()) return;
            if (policy.releasePollingDemand()) cancelScheduledPoll();
        }
    }

    private final class RequestRecord implements LyricsRequest {
        final int generation;
        final NativeSpicyLyricsHook.LyricsResultCallback callback;
        final LyricsSessionLifecycle.HandleState lifetime =
                new LyricsSessionLifecycle.HandleState();

        RequestRecord(int generation, NativeSpicyLyricsHook.LyricsResultCallback callback) {
            this.generation = generation;
            this.callback = callback;
        }

        @Override public void close() {
            if (!lifetime.close()) return;
            requests.remove(this);
            releasePollIfIdle();
        }
    }

    /**
     * One demand lease held for as long as any surface is waiting on lyrics. Reference counted
     * because a surface can be rebuilt while an older request is still settling.
     */
    private synchronized void retainPoll() {
        if (pollLeases++ == 0) pollLease = acquirePollingDemand();
    }

    private void releasePollIfIdle() {
        PollingDemandLease closing = null;
        synchronized (this) {
            if (pollLeases == 0 || !requests.isEmpty()) return;
            pollLeases = 0;
            closing = pollLease;
            pollLease = null;
        }
        if (closing != null) closing.close();
    }
}
