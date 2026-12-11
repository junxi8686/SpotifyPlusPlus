package com.spotifyplusplus.hooks;

import android.app.Activity;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.spotifyplusplus.ui.SettingsUiStrings;
import com.spotifyplusplus.lyrics.LyricsDocument;
import com.spotifyplusplus.lyrics.catalog.CatalogPickerModel;
import com.spotifyplusplus.lyrics.catalog.CatalogPickerState;
import com.spotifyplusplus.lyrics.catalog.CatalogSource;
import com.spotifyplusplus.lyrics.providers.SpicyOrgKeyStore;
import com.spotifyplusplus.settings.RowSyncPlan;
import com.spotifyplusplus.ui.ActionIconDrawable;
import com.spotifyplusplus.ui.PanelDialog;
import com.spotifyplusplus.xposed.XpLog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Source picker in the panel's visual language. One {@link CatalogPickerState} owns what the picker
 * shows; every tap, load, and session tick becomes a transition on it, and the rows are patched in
 * place from its projection. The dialog is therefore never closed to show an outcome: a delete
 * confirmation, a pending check, and a loaded result all land on the rows that are already there.
 *
 * <p>Rows are still {@link CatalogPickerModel} output and every action still routes through
 * {@link LyricsHost}, so a selection change flows through the shared session and now playing
 * updates together with fullscreen. Selecting stored data makes zero requests; tapping an unchecked
 * source checks it.
 *
 * <p>Public so Settings can open the same picker scoped to the current song.
 */
public final class LyricsSourcePickerDialog implements LyricsSessionManager.Listener {
    private static final String TAG = "[SpotifyPlusSourcePicker]";
    /** How long a delete stays armed before it reverts on its own. */
    /** How long to wait for the store to commit before reading the rows again. */
    /** How long to wait for the opening load to name the track before starting the walk. */
    private static final long AUTO_CHECK_POLL_MS = 150L;
    // 15 s, not 3 s: the walk is the only tap-free check of every source, and the catalog
    // state can arrive well after the dialog opens.
    private static final int AUTO_CHECK_ATTEMPTS = 100;

    /** Row re-read interval while checks are landing, how long to keep it up, and its state. */
    private static final long ROW_TICK_MS = 500L;
    private static final int ROW_TICK_MAX = 24;
    private int rowTickGeneration;
    private int ticksRemaining;

    private static final long ARM_EXPIRY_MS = 4000L;

    /** How long a started command may hold its row before the row is released again. */
    private static final long RUN_TIMEOUT_MS = 20000L;

    /** Bumped per started command; used so a completed command stops its own watchdog early. */
    private long runSerial;
    /** A climb that shows no fetch within this window is treated as never started. */
    private static final long CLIMB_SETTLE_MS = 3000L;
    private static final String KEY_CHECK_ALL = CatalogPickerModel.RowKind.ACTION_CHECK_ALL.name();

    /** Request code for the owner's own TTML file picker; no other picker uses it. */
    private static final int TTML_PICKER_REQUEST_CODE = 10261;

    /** Where short confirmations land (the fullscreen status line). */
    public interface StatusSink {
        void show(String message);
    }

    /** One session command, run with the callback that reports its outcome. */
    private interface ActionStart {
        void run(LyricsHost.CatalogActionCallback callback);
    }

    private final Activity activity;
    private final LyricsHost host;
    private final SettingsUiStrings strings;
    private final StatusSink status;
    private final Handler handler = new Handler(Looper.getMainLooper());
    /** Mounted row views by state key, in mount order; the sync plan reads it as current keys. */
    private final Map<String, RowView> mounted = new LinkedHashMap<>();

    private PanelDialog dialog;
    private LinearLayout rows;
    private CatalogPickerState state;
    private LyricsSessionManager.SessionSubscription subscription;
    private LyricsSessionManager.PollingDemandLease lease;
    private boolean closed;
    private LyricsHost.CatalogActionCallback opening;
    /** The last session tick seen; ticks arrive every 200 ms, so only a change reloads. */
    private boolean tickPrimed;
    /** One bounded row reload while waiting for the opening walk's rows; see autoCheckWhenReady. */
    private boolean autoCheckReloaded;
    /**
     * Track whose opening check already ran, shared across panel instances.
     *
     * <p>Static on purpose: the panel is built fresh on every open, so an instance field would
     * forget and re-check every provider each time.
     */
    private static volatile String checkedTrackUri = "";
    private String tickTrackUri = "";
    private int tickGeneration;
    private String tickStatus = "";
    /** The provider the lyrics on screen came from, shown in the title when stored rows are empty. */
    private String liveSource = "";
    private boolean tickFetchInFlight;

    private LyricsSourcePickerDialog(Activity activity, LyricsHost host, SettingsUiStrings strings,
                                     StatusSink status) {
        this.activity = activity;
        this.host = host;
        this.strings = strings;
        this.status = status;
    }

    public static void show(Activity activity, LyricsHost host, SettingsUiStrings strings,
                            StatusSink status) {
        show(activity, host, strings, status, "");
    }

    /**
     * As {@link #show(Activity, LyricsHost, SettingsUiStrings, StatusSink)}, naming the source the
     * lyrics on screen actually came from. The picker reads the catalog, which can be empty for a
     * track that is already rendering - a document served from the response cache never became a
     * stored candidate. Without the name in the title the menu then told the owner that nothing was
     * saved while their lyrics sat behind it, which reads as a broken panel rather than an empty
     * catalog.
     */
    public static void show(Activity activity, LyricsHost host, SettingsUiStrings strings,
                            StatusSink status, String liveSource) {
        if (activity == null || host == null) return;
        LyricsSourcePickerDialog picker = new LyricsSourcePickerDialog(activity, host, strings, status);
        picker.liveSource = liveSource == null ? "" : liveSource;
        picker.open();
    }

    static LyricsSourcePickerDialog showForAgent(Activity activity, LyricsHost host,
            SettingsUiStrings strings, LyricsHost.CatalogActionCallback opening) {
        LyricsSourcePickerDialog picker = new LyricsSourcePickerDialog(activity, host, strings,
                message -> { });
        picker.opening = opening;
        picker.open();
        return picker;
    }

    boolean isOpen() {
        return !closed && dialog != null;
    }

    boolean isShowing() {
        return isOpen() && dialog.isShowing();
    }

    void dismiss() {
        if (dialog != null) dialog.dismiss();
        close();
    }

    private void completeOpening(boolean success, String detail) {
        LyricsHost.CatalogActionCallback callback = opening;
        opening = null;
        if (callback != null) callback.onComplete(success, detail);
    }

    // --- Lifecycle ---

    /** Opens the picker for the session's current track; no track means nothing to choose. */
    private void open() {
        try {
            String uri = host.catalogTrackUri();
            if (uri == null || uri.isEmpty()) {
                completeOpening(false, "No current track");
                close();
                return;
            }
            state = CatalogPickerState.initial(uri);
            String title = text(strings, "source_picker_title", "Choose lyrics source");
            if (!liveSource.isEmpty()) {
                title = title + "  ·  " + text(strings, "source_picker_showing", "showing %1$s")
                        .replace("%1$s", liveSource);
            }
            dialog = new PanelDialog(activity, title);
            rows = new LinearLayout(activity);
            rows.setOrientation(LinearLayout.VERTICAL);
            dialog.add(rows);
            // Each row carries the panel's 8 dp gap; the container must not add a second one.
            ((LinearLayout.LayoutParams) rows.getLayoutParams()).bottomMargin = 0;
            dialog.onDismiss(this::close);
            reload();
            // Walk every enabled source once the panel is up.
            //
            // Started here, in the opening path, and nowhere else. It was briefly started from
            // reload(), which is called by document changes and session ticks as well as by the
            // open - and the walk's own first step calls reload(), so each pass started another,
            // the state was reset by each of them, and the walk never began. One call per open is
            // what this wants to be.
            //
            // The poll inside waits for the track uri, which the opening load fills in
            // asynchronously; calling the walk before that is what made the previous attempt a
            // no-op, because the walk's own first check drops a request whose track is unknown.
            handler.post(() -> autoCheckWhenReady(AUTO_CHECK_ATTEMPTS));
        } catch (Throwable t) {
            XpLog.log(TAG + " picker show failed: " + t);
            close();
        }
    }

    /** The picker is showing; ticks are what keep its rows honest, and the lease makes them come. */
    private void present() {
        dialog.show();
        completeOpening(true, "opened track=" + state.trackUri);
        XpLog.log(TAG + " picker opened rows=" + rows.getChildCount());
        try {
            subscription = host.subscribeLyricsSession(this);
            lease = host.acquireLyricsPollingDemand();
        } catch (Throwable t) {
            XpLog.log(TAG + " picker watch failed: " + t);
        }
    }

    /** The user closed the picker, so nothing keeps ticking or loading on its behalf. */
    private void close() {
        completeOpening(false, "picker closed before opening");
        closed = true;
        handler.removeCallbacksAndMessages(null);
        release(subscription);
        release(lease);
        subscription = null;
        lease = null;
    }

    private static void release(AutoCloseable held) {
        if (held == null) return;
        try {
            held.close();
        } catch (Throwable ignored) {
        }
    }

    // --- Rows ---

    /** Asks for a fresh set of rows: a new serial, then the load that carries it. */
    private void reload() {
        if (closed) return;
        dispatch(state.requestLoad());
        load();
    }

    /** Fetches the rows the current serial asked for. The reducer drops stale and superseded ones. */
    private void load() {
        if (closed) return;
        final int serial = state.loadSerial();
        try {
            host.loadCatalogPickerRows((uri, loaded) -> {
                if (closed) return;
                try {
                    dispatch(state.withRows(uri, serial, loaded));
                } catch (Throwable t) {
                    XpLog.log(TAG + " picker render failed: " + t);
                    completeOpening(false, "picker render failed");
                    dismiss();
                }
            });
        } catch (Throwable t) {
            XpLog.log(TAG + " picker load failed: " + t);
            completeOpening(false, "picker load failed");
            dismiss();
        }
    }

    /**
     * Fetches rows for a serial a transition already requested. A tick that only observed fetch
     * activity raises no serial, so nothing is asked for there.
     */
    private void loadIfSerialRose(int before) {
        if (!closed && state.loadSerial() > before) load();
    }

    private void dispatch(CatalogPickerState next) {
        if (closed || next == state) return;
        state = next;
        render();
    }

    // --- Session ---

    @Override
    public void onSessionChanged(LyricsSessionManager.Snapshot snapshot) {
        try {
            if (closed || snapshot == null) return;
            String uri = snapshot.trackUri == null ? "" : snapshot.trackUri;
            boolean inFlight = host.catalogFetchInFlight();
            // The first tick only records the baseline: the opening load already read this state.
            boolean tickChanged = tickPrimed
                    && (!uri.equals(tickTrackUri) || snapshot.generation != tickGeneration
                    || !same(snapshot.status, tickStatus) || inFlight != tickFetchInFlight);
            tickPrimed = true;
            tickTrackUri = uri;
            tickGeneration = snapshot.generation;
            tickStatus = snapshot.status;
            tickFetchInFlight = inFlight;
            if (!uri.equals(state.trackUri)) {
                dispatch(state.trackChanged(uri));
                reload();
                return;
            }
            int before = state.loadSerial();
            dispatch(state.fetchObserved(inFlight));
            loadIfSerialRose(before);
            if (tickChanged) reload();
        } catch (Throwable t) {
            XpLog.log(TAG + " picker session tick failed: " + t);
        }
    }

    @Override
    public void onDocumentChanged(LyricsSessionManager.Snapshot snapshot,
                                  LyricsDocument document) {
        try {
            reload();
        } catch (Throwable t) {
            XpLog.log(TAG + " picker document change failed: " + t);
        }
    }

    /** True once the projected rows actually carry at least one identifiable source. */
    private boolean hasSourceRows() {
        try {
            for (CatalogPickerState.Shown row : state.project(checkingLabel(), confirmLabel())) {
                if (row.source != null && row.source.kind == CatalogPickerModel.RowKind.SOURCE
                        && row.source.sourceId != null) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * Starts the opening walk once the track is actually known.
     *
     * <p>Calling run() straight away did nothing: its first check compares the host's track with
     * the state's, and the state's is filled by the asynchronous opening load - so at open the
     * comparison failed and the walk was never started. Rather than drop the walk, wait for the
     * uri to arrive, re-reading the rows while waiting so the stored ones are on screen first.
     */
    private void autoCheckWhenReady(int attemptsLeft) {
        if (closed) return;
        if (attemptsLeft <= 0) {
            // Never abandon the opening walk silently: it is the only thing that checks every
            // source without a tap, so a tracker that ran out of attempts used to leave every
            // rows on "tap to check" with nothing in the log to tell that from never checking.
            XpLog.log(TAG + " picker auto check abandoned uri=" + host.catalogTrackUri()
                    + " stateUri=" + (state == null ? "" : state.trackUri)
                    + " rows=" + (state == null || state.rows == null ? 0 : state.rows.size()));
            return;
        }
        try {
            String uri = host.catalogTrackUri();
            boolean known = uri != null && !uri.isEmpty() && uri.equals(state.trackUri);
            if (known) {
                // Each track is checked once. Opening the panel again for the same track shows the
                // stored outcomes instead of re-asking every provider: the answers do not change
                // within a track, and re-checking every one on every open burned the providers'
                // rate limits for nothing. A different track re-checks, and the per-row taps
                // still force a single source whenever the owner wants one.
                if (uri.equals(checkedTrackUri)) {
                    XpLog.log(TAG + " picker auto check skipped, already checked track="
                            + uri);
                    return;
                }
                // The rows have to exist before a walk can check anything. trackChanged() empties
                // them, and this very method is what sets the uri - so treating "uri known" as
                // ready made the walk run against an empty list. That is the "started for 0
                // sources" line in the log, and why no source was ever checked on open.
                if (!hasSourceRows()) {
                    if (!autoCheckReloaded) {
                        // Reload once, not every tick: reload() completing re-enters this path, and
                        // an unconditional reload here looped poll -> reload -> poll.
                        autoCheckReloaded = true;
                        reload();
                    }
                    handler.postDelayed(() -> autoCheckWhenReady(attemptsLeft - 1), AUTO_CHECK_POLL_MS);
                    return;
                }
                checkEverySource();
                return;
            }
            // Deliberately no reload() here. This method is polled, and reload() is where it used
            // to be started from, so calling it closed a loop: poll -> reload -> poll. The
            // opening load already ran and the session ticks re-read the rows, so there is
            // nothing to drive from here.
            dispatch(state.trackChanged(uri == null ? "" : uri));
        } catch (Throwable t) {
            XpLog.log(TAG + " picker auto check failed: " + t);
            return;
        }
        handler.postDelayed(() -> autoCheckWhenReady(attemptsLeft - 1), AUTO_CHECK_POLL_MS);
    }

    /**
     * One check per source row, each independent of the others.
     *
     * <p>Not the ordered walk. That action asks each enabled source in turn and waits for each
     * answer before asking the next, so a single source that never calls back parks the whole thing -
     * the log's own words are that Apple Music's fetch "has been seen to leave the whole chain
     * waiting forever", and the panel's check-all row had to be removed for exactly that reason.
     * Used as the opening check it did the same thing again: the walk started, never finished, the
     * watchdog released it at twenty seconds, and every row fell back to "tap to check".
     *
     * <p>Independently, a slow source costs its own row and nothing else. Each marks its own row
     * busy, so each shows the checking label while it runs, and each settles to a tick or a cross as
     * it answers.
     */
    private void checkEverySource() {
        if (closed) return;
        List<CatalogPickerState.Shown> shown;
        try {
            shown = state.project(checkingLabel(), confirmLabel());
        } catch (Throwable t) {
            XpLog.log(TAG + " picker auto check failed: " + t);
            return;
        }
        int started = 0;
        int sourceRows = 0;
        int skippedBusy = 0;
        int skippedNoId = 0;
        StringBuilder walked = new StringBuilder();
        for (CatalogPickerState.Shown row : shown) {
            if (row.source == null || row.source.kind != CatalogPickerModel.RowKind.SOURCE) continue;
            sourceRows++;
            if (row.source.sourceId == null) {
                skippedNoId++;
                continue;
            }
            if (row.pending) {
                skippedBusy++;
                continue;
            }
            final com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId sourceId =
                    row.source.sourceId;
            // Empty success message on purpose: this walk covers every source at once, and the
            // rows report themselves, so a message each was six lines of noise per open.
            run(row.key, callback -> host.refreshCatalogSource(sourceId, callback), "");
            if (walked.length() > 0) walked.append(',');
            walked.append(sourceId.id);
            started++;
        }
        // The counts matter: "started for 0 sources" with rows on screen means the rows were all
        // reported busy or unidentified, which is a different fault from the panel opening before
        // its catalog state arrived. Without the split the two look identical in the log. The ids
        // matter as much: the walk naming the source it asked is the only record that a tap-free
        // check ever reached it.
        XpLog.log(TAG + " picker auto check started for " + started + " sources"
                + " rows=" + shown.size() + " sourceRows=" + sourceRows
                + " skippedBusy=" + skippedBusy + " skippedNoId=" + skippedNoId
                + " asked=[" + walked + "]"
                + " climb=" + state.climb);
        // Remember only when the walk actually covered sources; a panel that opened before its
        // rows existed must not mark the track as done and suppress the real check.
        if (started > 0) checkedTrackUri = state.trackUri == null ? "" : state.trackUri;
    }

    /**
     * Keeps the rows current while anything is still landing.
     *
     * <p>Needed because the notifications are asymmetric: a source that succeeds hands over a
     * document and {@link #onDocumentChanged} reloads, while a source that fails hands over nothing
     * and no callback fires at all. Rows for the failing sources therefore kept their previous state
     * until the panel was closed and reopened - which is what the owner saw after clearing: the
     * successful rows updated and the rest did not.
     *
     * <p>A tick rather than one more callback, because the failure paths are several and share no
     * single notification. Rows are re-read from the store, so this cannot invent state; it stops as
     * soon as no fetch is in flight, and the remaining ticks are capped so a panel left open settles
     * instead of polling for ever.
     */
    private void startRowTicker() {
        rowTickGeneration++;
        final int generation = rowTickGeneration;
        handler.postDelayed(new Runnable() {
            @Override public void run() {
                if (closed || generation != rowTickGeneration) return;
                boolean inFlight = false;
                try {
                    inFlight = host.catalogFetchInFlight();
                } catch (Throwable ignored) {
                }
                reload();
                ticksRemaining = inFlight ? ROW_TICK_MAX : Math.max(0, ticksRemaining - 1);
                if (ticksRemaining > 0) handler.postDelayed(this, ROW_TICK_MS);
            }
        }, ROW_TICK_MS);
    }

    // --- Rendering ---

    /** Keyed sync: stale views out, mounted views patched, missing ones built, order projected. */
    private void render() {
        if (closed || dialog == null || rows == null) return;
        List<CatalogPickerState.Shown> shown = state.project(checkingLabel(), confirmLabel());
        Map<String, CatalogPickerState.Shown> byKey = new LinkedHashMap<>();
        List<String> keys = new ArrayList<>(shown.size());
        for (CatalogPickerState.Shown row : shown) {
            byKey.put(row.key, row);
            keys.add(row.key);
        }
        RowSyncPlan plan = RowSyncPlan.of(keys, new ArrayList<>(mounted.keySet()));
        for (String dead : plan.removals) {
            RowView stale = mounted.remove(dead);
            if (stale != null) rows.removeView(stale.root);
        }
        for (int index = 0; index < plan.order.size(); index++) {
            String key = plan.order.get(index);
            CatalogPickerState.Shown row = byKey.get(key);
            if (row == null) continue;
            RowView view = mounted.get(key);
            if (view == null) {
                view = new RowView(key);
                mounted.put(key, view);
            }
            patch(view, row);
            // Move only a misplaced row: detaching drops accessibility focus and touch state.
            if (rows.indexOfChild(view.root) != index) {
                rows.removeView(view.root);
                rows.addView(view.root, Math.min(index, rows.getChildCount()), view.params);
            }
        }
        if (!dialog.isShowing() && !shown.isEmpty()) present();
        // Subtitles change height as rows move between states, so the card refits every render.
        if (dialog.isShowing()) dialog.refit();
    }

    private void patch(RowView view, CatalogPickerState.Shown shown) {
        CatalogPickerModel.Row row = shown.row;
        view.title.setText((row.selected ? "✓ " : "") + row.title);
        view.title.setTextColor(row.selected ? PanelDialog.COL_ACCENT : PanelDialog.COL_TITLE);
        // A SpicyLyrics.org source row is selectable but can never deliver until the owner has
        // stored their own client key. Saying so on the row is the only place the requirement is
        // discoverable at the moment the owner is choosing a source; the settings row that stores
        // the key is named in the text so the next step is obvious.
        String subtitle = row.kind == CatalogPickerModel.RowKind.SOURCE && !shown.pending && !row.stored
                && row.sourceId == CatalogSource.SourceId.SPICY_ORG
                && !SpicyOrgKeyStore.has(activity)
                ? text(strings, "source_picker_spicy_key_required",
                        "Add your personal client key in Settings")
                : row.subtitle;
        view.subtitle.setText(subtitle);
        patchTrailing(view, row);
        view.root.setContentDescription(row.title + ", " + subtitle
                + (row.selected ? ", selected" : ""));
        view.root.setEnabled(!shown.pending);
        view.root.setAlpha(shown.pending ? 0.5f : 1f);
        // Holding a row is only meaningful for a stored candidate; every other row clears the menu.
        boolean holdable = shown.source.kind == CatalogPickerModel.RowKind.SOURCE
                && shown.source.stored;
        view.root.setOnLongClickListener(holdable ? v -> openMenu(shown.source) : null);
        view.root.setLongClickable(holdable);
    }

    /**
     * Right-aligned status glyph, created only for a row that needs one. Stored sources show a
     * green circle-tick, fetched-but-empty ones an X, and the delete action a trash icon; rows
     * with no outcome have none, so every row's text starts at the same inset.
     */
    private void patchTrailing(RowView view, CatalogPickerModel.Row row) {
        ActionIconDrawable.Kind kind;
        int color;
        if (row.kind == CatalogPickerModel.RowKind.ACTION_DELETE_TRACK) {
            kind = ActionIconDrawable.Kind.DELETE;
            color = PanelDialog.COL_SUMMARY;
        } else if (row.kind == CatalogPickerModel.RowKind.SOURCE
                && row.mark != CatalogPickerModel.DataMark.NONE) {
            boolean have = row.mark == CatalogPickerModel.DataMark.HAVE;
            kind = have ? ActionIconDrawable.Kind.CIRCLE_CHECK : ActionIconDrawable.Kind.CLOSE;
            color = have ? PanelDialog.COL_ACCENT : PanelDialog.COL_SUMMARY;
        } else {
            if (view.trailing != null) {
                view.root.removeView(view.trailing);
                view.trailing = null;
            }
            return;
        }
        if (view.trailing == null) {
            ImageView icon = new ImageView(activity);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            LinearLayout.LayoutParams iconParams = new LinearLayout.LayoutParams(dp(24), dp(24));
            iconParams.leftMargin = dp(8);
            icon.setLayoutParams(iconParams);
            view.root.addView(icon);
            view.trailing = icon;
        }
        view.trailing.setImageDrawable(new ActionIconDrawable(kind, color, density()));
    }

    private String checkingLabel() {
        return text(strings, "source_picker_checking", "Checking") + "…";
    }

    private String confirmLabel() {
        return text(strings, "source_picker_confirm_delete", "Tap again to delete");
    }

    /**
     * The names of the sources the phrase will actually be sent to, as one line.
     *
     * <p>The phrase is not addressed to one provider, and which providers are asked is a setting
     * the owner may not have looked at recently - so the panel says both, rather than leaving them
     * to work out whose spelling to type and where it will go.
     */
    private String enabledSourceNames() {
        StringBuilder names = new StringBuilder();
        try {
            com.spotifyplusplus.lyrics.catalog.CatalogPickerModel.Text adapter =
                    (name, fallback) -> text(strings, name, fallback);
            for (com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId source
                    : com.spotifyplusplus.lyrics.catalog.CatalogPolicy.read(activity).enabledOrder) {
                if (names.length() > 0) names.append(" / ");
                names.append(com.spotifyplusplus.lyrics.catalog.CatalogPickerModel
                        .displaySource(source, adapter));
            }
        } catch (Throwable ignored) {
            return "";
        }
        return names.toString();
    }

    /**
     * The system document picker for one {@code .ttml} file.
     *
     * <p>The result comes back through {@link ActivityResultBridge}: this dialog lives inside
     * Spotify's activity, whose own {@code onActivityResult} knows nothing about our request. The
     * picked file is copied into the app cache first, because the picker's content grant does not
     * outlive the process and the parser wants a plain stream it can read off the main thread.
     *
     * <p>Only {@code .ttml} is accepted, and never more than
     * {@link com.spotifyplusplus.lyrics.providers.LocalLyricsImport#MAX_BYTES}: the file becomes
     * stored lyrics, so it gets the same ceiling and the same refusal the import itself applies.
     */
    private void pickTtml(String key) {
        android.content.Intent intent = new android.content.Intent(
                android.content.Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(android.content.Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(android.content.Intent.EXTRA_MIME_TYPES, new String[]{
                "application/ttml+xml", "application/xml", "text/xml", "text/plain",
                "application/octet-stream"});
        ActivityResultBridge.start(activity, intent, TTML_PICKER_REQUEST_CODE, data -> {
            android.net.Uri uri = data == null ? null : data.getData();
            if (closed || uri == null) return;
            new Thread(() -> {
                final java.io.File copy = copyTtmlToCache(uri);
                handler.post(() -> {
                    if (closed) {
                        if (copy != null) copy.delete();
                        return;
                    }
                    if (copy == null) {
                        status(text(strings, "source_picker_import_failed",
                                "Could not read that TTML file"));
                        return;
                    }
                    run(key, callback -> host.importLocalLyrics(copy,
                                    (success, detail) -> {
                                        copy.delete();
                                        callback.onComplete(success, detail);
                                    }),
                            text(strings, "source_picker_import_done", "Imported lyrics"));
                });
            }, "SpicyTtmlCopy").start();
        });
    }

    /**
     * Copies the picked document next to the app's own cache; null when it is not a {@code .ttml},
     * cannot be opened, or is over the import's size ceiling. The picker's own name is what is
     * checked: a content provider may serve any MIME type for a file it did not name.
     */
    private java.io.File copyTtmlToCache(android.net.Uri uri) {
        java.io.File dir = new java.io.File(activity.getCacheDir(), "spicyex_ttml");
        String name = "";
        try (android.database.Cursor cursor = activity.getContentResolver().query(uri,
                new String[]{android.provider.OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst() && cursor.getString(0) != null) {
                name = cursor.getString(0);
            }
        } catch (Throwable ignored) {
            // A provider that will not name the file is still read; its content decides.
        }
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        // Only .ttml, as promised by the row: an .xml or an .lrc picked by mistake is refused
        // here rather than parsed into whatever the TTML reader can salvage from it.
        if (!lower.isEmpty() && !lower.endsWith(".ttml")) return null;
        java.io.File out = new java.io.File(dir, "import-"
                + System.currentTimeMillis() + ".ttml");
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            long total = 0L;
            try (java.io.InputStream in = activity.getContentResolver().openInputStream(uri);
                 java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                if (in == null) return null;
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    total += read;
                    if (total > com.spotifyplusplus.lyrics.providers.LocalLyricsImport.MAX_BYTES) {
                        throw new java.io.IOException("too large");
                    }
                    os.write(buffer, 0, read);
                }
            }
            return total > 0L ? out : null;
        } catch (Throwable error) {
            out.delete();
            return null;
        }
    }

    /**
     * The one place a model is never asked, and no threshold decides anything.
     *
     * <p>Every automatic path in this module answers "is this the same recording?" - by score, by
     * script folding, or by a model. All three can be wrong in the case that actually happens: a
     * release catalogued under a different name. "反乌托邦 - 拼接版" against "拼接乌托邦" is not a
     * spelling difference and no amount of folding reaches it.
     *
     * <p>So here the owner is simply shown what the provider returned - title and performers, as
     * the provider wrote them - and picks the row themselves. The choice is then fetched by id,
     * with no search, no ranking and no arbiter in between.
     */
    private void promptManualSearch(String key) {
        final com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable[] chosen = {
                com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable.NETEASE};
        final PanelDialog prompt = new PanelDialog(activity,
                text(strings, "source_picker_manual_title", "Search lyrics by name"));
        prompt.paragraph(text(strings, "source_picker_manual_help",
                "Searched exactly as typed, in the one source you pick, with no matching and no "
                        + "model involved: every result comes back and you choose. "
                        + "Applies to this track only."));
        prompt.paragraph(text(strings, "source_picker_manual_source", "Search in"));
        // All of them listed at once, each a row that selects on tap. The earlier shape hid them
        // behind a dropdown whose only feedback was its own label - so picking a second source
        // looked like nothing had happened, and the label went on naming the first one.
        final java.util.List<TextView> marks = new java.util.ArrayList<>();
        for (final com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable source
                : com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable.values()) {
            final int index = marks.size();
            marks.add(prompt.checkRow(source.zhName, "", () -> {
                chosen[0] = source;
                for (int i = 0; i < marks.size(); i++) {
                    marks.get(i).setText(i == index ? "✓" : "");
                }
            }));
        }
        marks.get(0).setText("✓");
        final android.widget.EditText field = prompt.field(false, "",
                text(strings, "source_picker_manual_hint", "Type the song title here"));
        prompt.primary(text(strings, "source_picker_manual_search", "Search"), () -> {
            String value = field.getText().toString().trim();
            if (value.isEmpty()) return;
            runManualSearch(key, chosen[0], value, null, 0);
        });
        prompt.secondary(text(strings, "settings_ai_cancel", "Cancel"), null);
        prompt.show();
    }

    /** Runs the phrase against one provider and shows everything it returned, unranked. */
    private void runManualSearch(final String key,
                                 final com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable source,
                                 final String query, final TextView which, final int offset) {
        final okhttp3.OkHttpClient http = manualHttp();
        okhttp3.Request request;
        if (source == com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable.QQ) {
            request = new okhttp3.Request.Builder()
                    .url(source.urlTemplate)
                    .post(okhttp3.RequestBody.create(
                            com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.qqRequestBody(query),
                            okhttp3.MediaType.parse("application/json; charset=utf-8")))
                    .header("User-Agent", MANUAL_UA)
                    .header("Referer", "https://y.qq.com/")
                    .build();
        } else {
            // NetEase pages by offset and is the only one of the three that does; the template
            // carries a literal offset=0 that later pages replace.
            String url = String.format(source.urlTemplate, android.net.Uri.encode(query));
            if (offset > 0) url = url.replace("offset=0", "offset=" + offset);
            request = new okhttp3.Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", MANUAL_UA)
                    .header("Referer", source == com.spotifyplusplus.lyrics.providers
                            .ManualLyricsSearch.Searchable.NETEASE
                            ? "https://music.163.com/" : "https://lrclib.net/")
                    .build();
        }
        status(text(strings, "source_picker_manual_searching", "Searching…"));
        http.newCall(request).enqueue(new okhttp3.Callback() {
            @Override public void onFailure(okhttp3.Call call, java.io.IOException e) {
                handler.post(() -> status(text(strings, "source_picker_manual_failed",
                        "Search failed")));
            }

            @Override public void onResponse(okhttp3.Call call, okhttp3.Response response) {
                final String body;
                try {
                    body = response.body() == null ? "" : response.body().string();
                } catch (Throwable t) {
                    handler.post(() -> status(text(strings, "source_picker_manual_failed",
                            "Search failed")));
                    return;
                }
                final java.util.List<com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Hit> hits =
                        com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.parse(source, body);
                handler.post(() -> showManualResults(key, source, hits, which, 0, query));
            }
        });
    }

    /** Third step: the provider's own list, one tappable row per result. */
    private void showManualResults(final String key,
                                   final com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable source,
                                   final java.util.List<com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Hit> hits,
                                   final TextView which, final int offset, final String query) {
        if (closed) return;
        final PanelDialog results = new PanelDialog(activity, source.zhName);
        if (hits.isEmpty() && offset == 0) {
            results.paragraph(text(strings, "source_picker_manual_none",
                    "That source returned nothing for this phrase. Try how it spells the title."));
            results.secondary(text(strings, "lyrics_ai_close", "Close"), null);
            results.show();
            return;
        }
        results.paragraph(text(strings, "source_picker_manual_pick",
                "Everything it returned, in its own words. Pick the row that is this recording."));
        for (final com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Hit hit : hits) {
            results.resultRow(hit.title, hit.artists, () -> {
                results.dismiss();
                selectManualHit(key, source, hit, which);
            });
        }
        // A mistyped title usually still lands near the right answer, so the list is not treated as
        // final: more pages stay reachable as long as the provider keeps returning rows.
        if (source == com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable.NETEASE
                && hits.size() >= 5) {
            results.checkRow(text(strings, "source_picker_manual_more", "Load more…"), "",
                    () -> {
                        results.dismiss();
                        runManualSearch(key, source, query, which, offset + hits.size());
                    });
        }
        results.secondary(text(strings, "settings_ai_cancel", "Cancel"), null);
        results.show();
    }

    /** The owner's pick: fetch exactly that id, with no search and no matching in the way. */
    private void selectManualHit(String key,
                                 com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Searchable source,
                                 com.spotifyplusplus.lyrics.providers.ManualLyricsSearch.Hit hit,
                                 TextView which) {
        com.spotifyplusplus.lyrics.providers.ManualLyricsQuery.armExact(
                source.id, hit.itemId, state.trackUri);
        if (which != null) which.setText(source.zhName);
        com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId catalogId;
        switch (source) {
            case QQ:
                catalogId = com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId.QQ;
                break;
            case LRCLIB:
                catalogId = com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId.LRCLIB;
                break;
            default:
                catalogId = com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId.NETEASE;
                break;
        }
        final com.spotifyplusplus.lyrics.catalog.CatalogSource.SourceId target = catalogId;
        run(key, callback -> host.refreshCatalogSource(target, callback),
                text(strings, "source_picker_manual_applied", "Using the lyrics you picked"));
    }

    /** One client for the chooser; it runs at most a couple of requests per use. */
    private static volatile okhttp3.OkHttpClient manualClient;

    private static okhttp3.OkHttpClient manualHttp() {
        okhttp3.OkHttpClient client = manualClient;
        if (client == null) {
            synchronized (LyricsSourcePickerDialog.class) {
                client = manualClient;
                if (client == null) {
                    client = new okhttp3.OkHttpClient.Builder()
                            .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                            .build();
                    manualClient = client;
                }
            }
        }
        return client;
    }

    private static final String MANUAL_UA =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) "
                    + "Chrome/120.0.0.0 Mobile Safari/537.36";

    // --- Taps ---

    private void onTap(String key) {
        try {
            CatalogPickerState.Shown row = shown(key);
            if (row == null) return;
            if (row.source.kind == CatalogPickerModel.RowKind.ACTION_DELETE_TRACK) {
                if (key.equals(state.armedKey)) {
                    run(key, host::deleteCatalogTrack,
                            text(strings, "source_picker_deleted", "Deleted saved lyrics"));
                    return;
                }
                CatalogPickerState armedState = state.armed(key);
                if (armedState == state) return;
                dispatch(armedState);
                final int armSerial = state.armSerial();
                handler.postDelayed(() -> dispatch(state.armExpired(armSerial)), ARM_EXPIRY_MS);
                return;
            }
            dispatch(state.disarmed());
            CatalogPickerModel.Row source = row.source;
            switch (source.kind) {
                case AUTO:
                    run(key, host::resetCatalogToAuto,
                            text(strings, "source_picker_selected", "Source selected"));
                    break;
                case SOURCE:
                    // Seating a stored candidate is only meaningful when the source actually
                    // produced usable text. A fetch that failed can still leave a non-empty
                    // candidate behind, and seating one of those is how a screen ends up showing a
                    // failed source as green with something that is not lyrics in it. The row still
                    // works: it falls through to the re-check below.
                    if (source.stored && !source.candidateId.isEmpty()
                            && source.mark == CatalogPickerModel.DataMark.HAVE) {
                        run(key, callback -> host.selectCatalogCandidate(source.candidateId,
                                callback), text(strings, "source_picker_selected",
                                "Source selected"));
                    } else if (source.checkable && source.sourceId != null) {
                        run(key, callback -> host.refreshCatalogSource(source.sourceId, callback),
                                text(strings, "source_picker_checked", "Source checked"));
                    }
                    break;
                case ACTION_CHECK_ALL:
                    run(key, host::refreshAllCatalogSourcesInOrder,
                            text(strings, "source_picker_checked", "Source checked"));
                    break;
                case ACTION_MANUAL_SEARCH:
                    promptManualSearch(key);
                    break;
                case ACTION_IMPORT:
                    pickTtml(key);
                    break;
                default:
                    break;
            }
        } catch (Throwable t) {
            XpLog.log(TAG + " picker action failed: " + t);
        }
    }

    /**
     * Starts one session command for a row. The track a command acts on is the session's, so the
     * guard read and the call happen in one main-thread frame: a command can never be issued for
     * the track the rows belonged to after the user has already moved on.
     */
    private void run(String key, ActionStart action, String successMessage) {
        if (closed || !state.canStart(key)) return;
        try {
            String uri = host.catalogTrackUri();
            if (uri == null || !uri.equals(state.trackUri)) {
                dispatch(state.trackChanged(uri == null ? "" : uri));
                reload();
                status(text(strings, "source_picker_track_changed", "Track changed"));
                return;
            }
            dispatch(state.started(key));
            // Watchdog. The ordered climb walks every enabled source in turn, and one of them can
            // simply never call back - Apple Music's fetch has been seen to leave the whole chain
            // waiting forever, which parked the panel on "checking" with no way out but closing it.
            // A row that is still running after this long is released so the owner can try again;
            // the command itself is untouched and reports into a picker that is showing its rows
            // again, exactly as it does for a slow-but-successful climb.
            final long serial = ++runSerial;
            handler.postDelayed(() -> {
                // Only the closed check. The serial guard that used to stand here made every
                // earlier watchdog give up the moment any other command finished: each one
                // bumped the serial, so a row whose command never called back had nobody left
                // to release it and sat on "checking" for good. finished() already does the
                // right thing when it is called twice or for a row that is not pending - it
                // returns unchanged - so calling it unconditionally is the safe direction.
                if (closed) return;
                // finished() and not disarmed(): only finished() takes the key out of the
                // pending set, and until it is out canStart(key) stays false - so the row
                // would stay locked on "checking" and the retry this message offers
                // would do nothing. That is the exact case the watchdog was written for.
                dispatch(state.finished(key, false));
                load();
                status(text(strings, "source_picker_timed_out", "Timed out — tap to try again"));
            }, RUN_TIMEOUT_MS);
            action.run(new LyricsHost.CatalogActionCallback() {
                @Override public void onProgress(String detail) {
                    // The ordered climb reports each source as it lands; reread rows so the
                    // picker stays live instead of waiting for the final outcome.
                    handler.post(() -> {
                        if (!closed) load();
                    });
                }

                @Override public void onComplete(boolean success, String detail) {
                    if (serial == runSerial) runSerial++;
                    complete(key, success, detail, successMessage);
                }
            });
        } catch (Throwable error) {
            XpLog.log(TAG + " picker action failed: " + error);
            complete(key, false, error.getMessage(), successMessage);
        }
    }

    /** One command's outcome: report it, release the row, then read the store it wrote. */
    private void complete(String key, boolean success, String detail, String successMessage) {
        try {
            // One line per command, so a row that ends without a tick says why in the log instead
            // of only in a toast the owner may never see. A success that stores nothing is exactly
            // the case this has to make visible: the fetch worked and the row still has no data.
            XpLog.log(TAG + " picker row settled row=" + key + " ok=" + success
                    + " detail=" + (detail == null ? "" : detail));
            // The detail is a provider failure, which is reported in English because the fetch
            // classifiers match on those phrases. It is translated here, on the way to the toast.
            String failure = detail == null || detail.isEmpty()
                    ? text(strings, "source_picker_failed", "Could not update source")
                    : com.spotifyplusplus.ui.LyricsErrorText.localize(detail);
            // Success is already on screen: the row carries its own tick, its subtitle and its
            // match status. Announcing each one again put six messages on the panel every time it
            // opened, one per source, which is noise rather than information. Failures still speak,
            // because a row that failed has nothing else to say.
            if (!success || (successMessage != null && !successMessage.isEmpty())) {
                status(success ? successMessage : failure);
            }
            if (closed) return;
            dispatch(state.finished(key, success));
            load();
            // A completed command usually starts more work behind it - a delete re-checks the
            // sources, a refresh re-seats the candidates - and the rows for whatever fails in
            // that follow-on work have no callback to announce it. Ticking covers them.
            startRowTicker();
            if (success && isCheckAll(key)) {
                handler.postDelayed(this::settleClimb, CLIMB_SETTLE_MS);
            }
        } catch (Throwable t) {
            XpLog.log(TAG + " picker action callback failed: " + t);
        }
    }

    /** An ordered climb that never showed a fetch settled without one; clear it and reread rows. */
    private void settleClimb() {
        if (closed) return;
        int before = state.loadSerial();
        dispatch(state.climbNeverStarted());
        loadIfSerialRose(before);
    }

    private static boolean isCheckAll(String key) {
        return KEY_CHECK_ALL.equals(key);
    }

    private CatalogPickerState.Shown shown(String key) {
        if (key == null || key.isEmpty()) return null;
        for (CatalogPickerState.Shown row : state.project(checkingLabel(), confirmLabel())) {
            if (key.equals(row.key)) return row;
        }
        return null;
    }

    // --- Long press ---

    /** Per-candidate actions over one stored row; the picker itself stays open behind the menu. */
    private boolean openMenu(CatalogPickerModel.Row row) {
        try {
            final String key = CatalogPickerState.key(row);
            final String candidateId = row.candidateId;
            PanelDialog menu = new PanelDialog(activity, row.title);
            menu.add(menuRow(text(strings, "source_picker_reject_wrong_match",
                    "Reject wrong match"), () -> {
                menu.dismiss();
                run(key, callback -> host.rejectCatalogCandidate(candidateId, callback),
                        text(strings, "source_picker_rejected", "Rejected match"));
            }));
            menu.add(menuRow(text(strings, "source_picker_remove_saved_candidate",
                    "Remove saved candidate"), () -> {
                menu.dismiss();
                run(key, callback -> host.removeCatalogCandidate(candidateId, callback),
                        text(strings, "source_picker_removed", "Removed saved candidate"));
            }));
            menu.show();
            return true;
        } catch (Throwable t) {
            XpLog.log(TAG + " picker hold menu failed: " + t);
            return false;
        }
    }

    private LinearLayout menuRow(String label, Runnable action) {
        int pad = dp(12);
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(pad, dp(10), pad, dp(10));
        row.setClickable(true);
        row.setFocusable(true);
        TextView title = new TextView(activity);
        title.setText(label);
        title.setTextColor(PanelDialog.COL_TITLE);
        title.setTextSize(16);
        row.addView(title, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        row.setContentDescription(label);
        row.setOnClickListener(v -> {
            if (action != null) action.run();
        });
        return row;
    }

    // --- Rows as views ---

    /** One mounted row; the views are kept so a rerender patches them instead of rebuilding. */
    private final class RowView {
        final LinearLayout root;
        final TextView title;
        final TextView subtitle;
        final LinearLayout.LayoutParams params;
        ImageView trailing;

        RowView(String key) {
            int pad = dp(12);
            root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.HORIZONTAL);
            root.setGravity(Gravity.CENTER_VERTICAL);
            root.setPadding(pad, dp(10), pad, dp(10));
            root.setClickable(true);
            root.setFocusable(true);
            // The listener captures the stable key only; the row it means is read on tap.
            root.setOnClickListener(v -> onTap(key));

            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams labelParams = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            labelParams.rightMargin = dp(8);

            title = new TextView(activity);
            title.setTextSize(16);
            title.setTypeface(Typeface.DEFAULT_BOLD);
            labels.addView(title);

            subtitle = new TextView(activity);
            subtitle.setTextColor(PanelDialog.COL_SUMMARY);
            subtitle.setTextSize(13);
            labels.addView(subtitle);

            root.addView(labels, labelParams);
            params = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            params.bottomMargin = dp(8);
        }
    }

    // --- Shared helpers ---

    private int dp(int value) {
        return Math.round(value * density());
    }

    private float density() {
        return activity.getResources().getDisplayMetrics().density;
    }

    private static boolean same(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private static String text(SettingsUiStrings strings, String name, String fallback) {
        try {
            return strings == null ? fallback : strings.get(name, fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private void status(String message) {
        if (status == null) return;
        try {
            status.show(message == null ? "" : message);
        } catch (Throwable ignored) {
        }
    }
}
