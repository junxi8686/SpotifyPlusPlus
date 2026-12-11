package com.spotifyplusplus.auto;

import com.spotifyplusplus.lyrics.DisplayLayoutGroup;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Bitmap;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import com.spotifyplusplus.lyrics.AppliedLine;
import com.spotifyplusplus.lyrics.FrameStyleBatcher;
import com.spotifyplusplus.lyrics.LyricsDocument;
import com.spotifyplusplus.lyrics.LyricsFrameRenderer;
import com.spotifyplusplus.lyrics.LyricsLineViewState;
import com.spotifyplusplus.lyrics.LyricsRenderConfig;
import com.spotifyplusplus.lyrics.LyricsRowViewFactory;
import com.spotifyplusplus.lyrics.LyricsTextFactory;
import com.spotifyplusplus.lyrics.SyllableSegment;
import com.spotifyplusplus.ui.Motion;
import com.google.android.flexbox.FlexboxLayout;
import com.google.android.flexbox.JustifyContent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Android Auto sizing and cadence adapter for Spicy's existing mounted-row engine. */
public final class AutoLyricsView extends FrameLayout implements Choreographer.FrameCallback {
    private final FrameLayout stage;
    private boolean creditOutro;
    private LinearLayout rowHost, outgoing;
    private long fadeStarted, transitions;
    private float outgoingAlpha;
    private Bitmap artwork;
    private long artworkFadeStarted, artworkFades;
    private long entranceStarted;
    private final Paint artworkPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final LyricsRowViewFactory factory;
    private final FrameStyleBatcher styles;
    private final LyricsFrameRenderer renderer;
    private final LyricsRenderConfig config;
    private final LyricsDocument document = new LyricsDocument();
    private AppliedLine source, mounted;
    private AppliedLine duetSource, duetMounted;
    private final LyricsDocument duetDocument = new LyricsDocument();
    private LinearLayout duetLeft, duetRight;
    private boolean duetActive, wasDuet;
    private List<AutoDuetLayout.DuetSectionId> duetSections = new ArrayList<>();
    private long repeatedLineReuses, duetTransitions;
    private Bundle sample, timelineSample;
    private String contentKey = "";
    private List<int[]> pages = new ArrayList<>();
    private int page = -1, fontSp;
    private float secondaryTextSp = 24f;
    private boolean active, scheduled, stress, planned, showSecondary = true;
    private boolean interlude;
    private AppliedLine dotTiming;
    private boolean musicNote;
    private Typeface nativeTypeface = Typeface.DEFAULT;
    private String fontFamily = "System fallback";
    private long localBoundarySwitches, lastBoundaryLateMs;
    private long previousFrame, frames, totalNanos, maxNanos;

    public AutoLyricsView(Context context) {
        super(context);
        setClipChildren(true);
        setClipToPadding(true);
        int padding = Math.round(12 * getResources().getDisplayMetrics().density);
        setPadding(padding, padding, padding, padding);
        stage = new FrameLayout(context);
        addView(stage, new LayoutParams(-1, -1));
        factory = new LyricsRowViewFactory(context, new LyricsTextFactory(context, null));
        styles = new FrameStyleBatcher(context);
        renderer = new LyricsFrameRenderer(context, styles);
        config = LyricsRenderConfig.read(context, null).forAndroidAuto();
        int font = context.getResources().getIdentifier("google_sans", "font", context.getPackageName());
        if (font != 0) try {
            nativeTypeface = Typeface.create(context.getResources().getFont(font), 400, false);
            fontFamily = "Android Auto Google Sans";
        } catch (android.content.res.Resources.NotFoundException ignored) { }
        document.type = "Syllable";
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    public void update(Bundle value) {
        timelineSample = value;
        Bundle next = value.getBundle("next");
        long nextAt = value.getLong("nextAtMs");
        long position = AutoPrototypePolicy.position(value.getLong("positionMs"), value.getLong("sampledAt"),
                value.getBoolean("playing"), value.getDouble("playbackRate", 1d), SystemClock.elapsedRealtime());
        creditOutro = value.getBoolean("creditOutroVisible");
        boolean advance = !creditOutro && !value.getBoolean("stress") && next != null && position >= nextAt;
        if (advance) {
            value = selectNext(value, next);
        }
        sample = value;
        if (immediateEntrance()) { artwork = null; entranceStarted = 0; }
        stress = value.getBoolean("stress");
        CharSequence creditLabels = creditText(value, " · ");
        musicNote = !creditOutro && !stress && "note".equals(value.getString("presentation", "note"));
        interlude = !creditOutro && !stress && (musicNote || value.getString("line", "").isEmpty());
        AppliedLine decoded = decode(value, stress);
        if (creditOutro) {
            decoded = new AppliedLine();
            decoded.text = creditText(value, "\n").toString();
            decoded.syntheticWords = true;
            decoded.startMs = value.getLong("lastVocalEndMs");
            decoded.endMs = Long.MAX_VALUE;
        }
        // A duet companion arrives as one nested row. Dot rows, credits, stress traffic and
        // non-projecting surfaces never pair, so the companion is dropped before any rendering.
        Bundle duetRow = value.getBundle("duet");
        duetSource = duetRow == null || stress || creditOutro || interlude
                || !AutoSurfaceFit.duetAllowed(String.valueOf(getTag()))
                ? null : decode(duetRow, false);
        if (duetSource != null && (duetSource.text == null || duetSource.text.trim().isEmpty()
                || duetSource.dotLine)) duetSource = null;
        String key = value.getInt("generation") + (interlude ? ":interlude:" + musicNote + ":" + decoded.startMs + ":" + decoded.endMs : ":" + value.getInt("lineIndex") + ":" + stress + ":" + contentSignature(decoded)) + ":duet:" + (duetSource == null ? "" : contentSignature(duetSource)) + ":config:" + AutoDisplaySettings.signature(value) + ":credit:" + creditOutro + ":" + creditLabels + ":" + value.getStringArrayList("creditUrls");
        boolean changed = !key.equals(contentKey);
        if (changed) {
            if (advance) { localBoundarySwitches++; lastBoundaryLateMs = position - nextAt; }
            contentKey = key; source = decoded;
            dotTiming = interlude && !musicNote
                    ? com.spotifyplusplus.lyrics.LyricTimeline.createAppliedDotRow(decoded.startMs, decoded.endMs, false) : null;
            pages = new ArrayList<>(); page = -1; planned = false;
            showSecondary = AutoSurfaceFit.secondaryAllowed(String.valueOf(getTag()));
        }
        active = true;
        if (changed || mounted == null) render(1f / 30f);
        schedule();
    }

    public void stop() {
        active = false;
        Choreographer.getInstance().removeFrameCallback(this);
        scheduled = false; previousFrame = 0;
        finishFade();
        artwork = null;
        entranceStarted = 0;
    }

    private void schedule() {
        long delay = 32;
        if (!scheduled && active && isAttachedToWindow() && isShown()) {
            scheduled = true; Choreographer.getInstance().postFrameCallbackDelayed(this, delay);
        }
    }

    @Override public void doFrame(long time) {
        scheduled = false;
        if (!active || !isAttachedToWindow() || !isShown()) return;
        float delta = previousFrame == 0 ? 1f / 30f : Math.min(.05f, (time - previousFrame) / 1_000_000_000f);
        previousFrame = time;
        if (timelineSample != null) {
            boolean outro = timelineSample.getBoolean("creditOutroVisible");
            if (outro != creditOutro || (!outro && timelineSample.getBundle("next") != null
                    && position() >= timelineSample.getLong("nextAtMs"))) update(timelineSample);
        }
        render(delta);
        if (artwork != null || entranceStarted != 0 || fadeStarted != 0 || (interlude && !musicNote)) invalidate();
        boolean pending = renderer.hasPendingAnimation(document, Collections.singleton(0),
                duetActive && duetLeft != null ? duetLeft : rowHost, 0, 0, 1);
        if (!pending && duetActive && duetRight != null && !duetDocument.appliedLines.isEmpty())
            pending = renderer.hasPendingAnimation(duetDocument, Collections.singleton(0), duetRight, 0, 0, 1);
        if (sample.getBoolean("playing") || fadeStarted != 0 || artwork != null || entranceStarted != 0 || pending) schedule();
    }

    private long position() {
        return AutoPrototypePolicy.position(sample.getLong("positionMs"), sample.getLong("sampledAt"),
                sample.getBoolean("playing"), sample.getDouble("playbackRate", 1d), SystemClock.elapsedRealtime());
    }

    private void render(float delta) {
        if (source == null || sample == null || getWidth() <= getPaddingLeft() + getPaddingRight()
                || getHeight() <= getPaddingTop() + getPaddingBottom()) return;
        int width = getWidth() - getPaddingLeft() - getPaddingRight();
        int height = getHeight() - getPaddingTop() - getPaddingBottom();
        int minimum = creditOutro ? 20 : "player".equals(getTag()) ? 40 : AutoSurfaceFit.MIN_SP;
        int maximum = creditOutro ? 24 : "weather".equals(getTag()) ? 28
                : AutoSurfaceFit.comfortableMaximum(width, getResources().getDisplayMetrics().scaledDensity);
        if (!planned) pages = creditOutro
                ? fits(source, minimum, width, height)
                    ? Collections.singletonList(new int[]{0, source.text.length()}) : Collections.emptyList()
                : AutoSurfaceFit.pages(source.text, source.displayLayoutGroups,
                    (start, end) -> fits(slice(source, start, end), minimum, width, height));
        if (!planned && pages.isEmpty() && showSecondary && !creditOutro) {
            showSecondary = false;
            pages = AutoSurfaceFit.pages(source.text, source.displayLayoutGroups,
                    (start, end) -> fits(slice(source, start, end), minimum, width, height));
        }
        planned = true;
        if (pages.isEmpty()) {
            AndroidAutoPrototype.rejectSurface(String.valueOf(getTag()), sampleKey(sample));
            finishFade();
            if (mounted != null) LyricsLineViewState.clear(mounted, rowHost, old -> LyricsLineViewState.invalidate(old, styles));
            mounted = null; stage.removeAllViews(); rowHost = null; document.appliedLines.clear(); fontSp = 0; page = -1;
            return;
        }
        int offset = sourceOffset(source, position());
        int selected = AutoSurfaceFit.pageAt(pages, offset);
        AppliedLine duetLine = duetSource == null || duetSource.text.isEmpty()
                ? null : slice(duetSource, 0, duetSource.text.length());
        boolean duet = duetLine != null;
        if (selected != page || duetActive != duet) {
            boolean repeated = false;
            int[] range = pages.get(selected);
            AppliedLine line = slice(source, range[0], range[1]);
            // The same rendered line repeating consecutively keeps every mounted view: only the
            // timing metadata is rebound, so the gradient restarts without a rebuild or crossfade.
            if (!duet && mounted != null && !creditOutro && !interlude && selected != page
                    && AutoRepeatedLine.sameRenderedLine(mounted, line,
                            showSecondary && AutoDisplaySettings.showReading(sample),
                            showSecondary && AutoDisplaySettings.showTranslation(sample))
                    && AutoRepeatedLine.rebindTiming(mounted, source, range[0], range[1])) {
                repeated = true;
                repeatedLineReuses++;
            }
            page = selected;
            if (repeated) {
                duetMounted = null; duetLeft = null; duetRight = null;
                duetDocument.appliedLines.clear();
                document.appliedLines.clear(); document.appliedLines.add(mounted);
                setContentDescription(mounted.text);
            } else {
                final AppliedLine pair = duetLine;
                int fitted = AutoSurfaceFit.largestSize(minimum, maximum, size -> pair == null
                        ? fits(line, size, width, height)
                        : fitsDuet(line, pair, size, width, height));
                if (fitted < 0 && duetLine != null) {
                    // A pair that cannot fit at the minimum size degrades to the solo row instead
                    // of truncating both columns.
                    duetLine = null;
                    duet = false;
                    fitted = AutoSurfaceFit.largestSize(minimum, maximum,
                            size -> fits(line, size, width, height));
                }
                fontSp = fitted;
                if (mounted != null) LyricsLineViewState.clear(mounted, null, old -> LyricsLineViewState.invalidate(old, styles));
                if (duetMounted != null && duetMounted != mounted)
                    LyricsLineViewState.clear(duetMounted, null, old -> LyricsLineViewState.invalidate(old, styles));
                mounted = slice(source, range[0], range[1]);
                duetMounted = duetLine == null ? null : slice(duetSource, 0, duetSource.text.length());
                View row;
                if (duetMounted == null) {
                    duetLeft = null; duetRight = null;
                    row = build(mounted, fontSp);
                } else {
                    // Two columns: each column owns one row view, so both keep their own mounted
                    // state and animate their own word timing.
                    List<AutoDuetLayout.DuetSectionId> current = new ArrayList<>();
                    current.add(new AutoDuetLayout.DuetSectionId(sample.getInt("generation"),
                            mounted.startMs, mounted.endMs, sample.getInt("lineIndex")));
                    Bundle companion = sample.getBundle("duet");
                    current.add(new AutoDuetLayout.DuetSectionId(sample.getInt("generation"),
                            duetMounted.startMs, duetMounted.endMs,
                            companion == null ? -1 : companion.getInt("lineIndex")));
                    List<AutoDuetLayout.DuetSectionId> slotted =
                            AutoDuetLayout.assignDuetSlots(current, duetSections);
                    duetSections = slotted;
                    // A continuing section keeps its column; a replacement inherits the vacated one.
                    boolean companionLeft = slotted.size() > 1 && slotted.get(0) == current.get(1);
                    duetLeft = componentColumn(build(companionLeft ? duetMounted : mounted, fontSp));
                    duetRight = componentColumn(build(companionLeft ? mounted : duetMounted, fontSp));
                    LinearLayout columns = new LinearLayout(getContext());
                    columns.setOrientation(LinearLayout.HORIZONTAL);
                    columns.setGravity(Gravity.CENTER);
                    columns.addView(duetLeft, new LinearLayout.LayoutParams(0, -2, 1f));
                    columns.addView(duetRight, new LinearLayout.LayoutParams(0, -2, 1f));
                    row = columns;
                }
                if (!creditOutro && row instanceof LinearLayout
                        && ((LinearLayout) row).getOrientation() == LinearLayout.VERTICAL) {
                    LinearLayout lyrics = (LinearLayout) row;
                    for (int i = 1; i < lyrics.getChildCount(); i++) if (lyrics.getChildAt(i) instanceof TextView)
                        secondaryTextSp = ((TextView) lyrics.getChildAt(i)).getTextSize()
                                / getResources().getDisplayMetrics().scaledDensity;
                }
                float currentAlpha = mainContent(rowHost) == null ? 1f : mainContent(rowHost).getAlpha();
                finishFade();
                boolean duetTransition = AutoDuetLayout.isDuetTransition(
                        duetActive ? AutoDuetLayout.MAX_CONCURRENT_LYRIC_LINES : 1,
                        duetMounted == null ? 1 : AutoDuetLayout.MAX_CONCURRENT_LYRIC_LINES);
                if (duetTransition) duetTransitions++;
                outgoing = rowHost;
                outgoingAlpha = currentAlpha;
                if (outgoing != null) {
                    mainContent(outgoing).setAlpha(currentAlpha);
                    // A duet scene keeps both columns' secondary rows until it leaves.
                    if (!duetTransition) hideSecondary(outgoing);
                }
                rowHost = new LinearLayout(getContext());
                rowHost.setOrientation(LinearLayout.VERTICAL);
                rowHost.addView(row, new LinearLayout.LayoutParams(-1, -2));
                stage.addView(rowHost, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));
                styles.clearPendingWrites();
                if (outgoing != null && Motion.animationsEnabled() && !immediateEntrance()) {
                    fadeStarted = SystemClock.elapsedRealtime(); transitions++; mainContent(rowHost).setAlpha(0f);
                } else finishFade();
                // Compose can mount during layout after the first child measurement. Lay out the
                // owned stage now so a paused first row does not wait for another content change.
                stage.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
                stage.layout(getPaddingLeft(), getPaddingTop(), getPaddingLeft() + width, getPaddingTop() + height);
                document.appliedLines.clear(); document.appliedLines.add(mounted);
                duetDocument.appliedLines.clear();
                if (duetMounted != null) duetDocument.appliedLines.add(duetMounted);
                setContentDescription(mounted.text);
            }
            // The lone survivor of a duet recenters instead of keeping its duet column slot.
            int sections = duetMounted == null ? 1 : 2;
            if (AutoDuetLayout.shouldRecenterAfterDuet(wasDuet, sections)) rowHost.setGravity(Gravity.CENTER);
            wasDuet = duetActive;
            duetActive = sections == 2;
        }
        if (!creditOutro && !interlude) {
            renderer.applySynced(document, Collections.singleton(0),
                    duetActive && duetLeft != null ? duetLeft : rowHost, config, position(), 0, delta, false);
            if (duetActive && duetRight != null && !duetDocument.appliedLines.isEmpty())
                renderer.applySynced(duetDocument, Collections.singleton(0), duetRight, config, position(), 0, delta, false);
        }
        else if (interlude && !musicNote && rowHost != null && rowHost.getChildCount() > 0 && rowHost.getChildAt(0) instanceof LinearLayout) {
            LinearLayout dots = (LinearLayout) rowHost.getChildAt(0);
            for (int i = 0; i < dots.getChildCount(); i++) dots.getChildAt(i).setAlpha(
                    Motion.animationsEnabled() ? AutoSurfaceFit.dotAlpha(dotTiming, position(), i) : 1f);
        }
        if (fadeStarted != 0) {
            long elapsed = SystemClock.elapsedRealtime() - fadeStarted;
            mainContent(rowHost).setAlpha(Math.min(1f, elapsed / (float) Math.max(210, Motion.dur(210))));
            mainContent(outgoing).setAlpha(outgoingAlpha * Math.max(0f, 1f - elapsed / (float) Math.max(130, Motion.dur(130))));
            if (elapsed >= Math.max(210, Motion.dur(210))) finishFade();
        }
    }

    private static View mainContent(LinearLayout host) {
        if (host == null || host.getChildCount() == 0) return null;
        View row = host.getChildAt(0);
        return row instanceof LinearLayout && ((LinearLayout) row).getOrientation() == LinearLayout.VERTICAL && ((ViewGroup) row).getChildCount() > 0
                ? ((ViewGroup) row).getChildAt(0) : row;
    }

    private static void hideSecondary(LinearLayout host) {
        View row = host.getChildAt(0);
        if (row instanceof LinearLayout && ((LinearLayout) row).getOrientation() == LinearLayout.VERTICAL) for (int i = 1; i < ((ViewGroup) row).getChildCount(); i++)
            ((ViewGroup) row).getChildAt(i).setVisibility(View.INVISIBLE);
    }

    private void finishFade() {
        if (outgoing != null) { stage.removeView(outgoing); outgoing = null; }
        View main = mainContent(rowHost);
        if (main != null) main.setAlpha(1f);
        fadeStarted = 0;
    }

    private View build(AppliedLine line, int size) {
        if (creditOutro) {
            TextView credit = new TextView(getContext());
            credit.setText(creditText(sample, "\n"));
            credit.setTextSize(secondaryTextSp); credit.setTextColor(android.graphics.Color.WHITE);
            credit.setTypeface(nativeTypeface); credit.setGravity(Gravity.CENTER);
            return credit;
        }
        if (musicNote) {
            TextView note = new TextView(getContext());
            note.setText("♪"); note.setTextSize(size * 2); note.setTextColor(android.graphics.Color.WHITE);
            note.setTypeface(nativeTypeface); note.setGravity(Gravity.CENTER);
            return note;
        }
        if (interlude) {
            LinearLayout dots = new LinearLayout(getContext());
            dots.setOrientation(LinearLayout.HORIZONTAL); dots.setGravity(Gravity.CENTER);
            for (int i = 0; i < 3; i++) {
                TextView dot = new TextView(getContext());
                dot.setText("•"); dot.setTextSize(size * 2); dot.setTextColor(android.graphics.Color.WHITE);
                dot.setTypeface(nativeTypeface); dot.setGravity(Gravity.CENTER);
                dots.addView(dot, new LinearLayout.LayoutParams(-2, -2));
            }
            return dots;
        }
        LyricsRowViewFactory.Options options = new LyricsRowViewFactory.Options();
        options.adaptiveTextSizeEnabled = false;
        options.textSizeMultiplier = size / 28f;
        options.lyricWeight = "Regular"; options.lyricsFont = "system";
        options.wordLevelFill = true; options.lineLevelFillTopDown = false;
        options.lineLevelFillSentence = true; options.sequentialLineFill = true;
        options.continuousSentenceFill = true;
        options.showRomanization = showSecondary && AutoDisplaySettings.showReading(sample);
        options.showJapaneseRomaji = options.showRomanization;
        options.showTranslation = showSecondary && AutoDisplaySettings.showTranslation(sample); options.translationBright = true;
        options.staticSecondaryText = true;
        options.attachTransliterationToWords = false;
        options.adaptiveSectioningEnabled = true;
        options.horizontalSafetyPadding = false;
        LinearLayout row = factory.build(line, options, null);
        center(row);
        applyNativeTypeface(row, line.syntheticWords || line.words.isEmpty());
        // Secondary rows have a stable readable size and a bounded reserve on small cards.
        for (int i = 1; i < row.getChildCount(); i++) if (row.getChildAt(i) instanceof TextView) {
            TextView text = (TextView) row.getChildAt(i);
            text.setTextSize(Math.max(20, Math.min(24, size * .72f)));
            text.setMaxLines(AutoSurfaceFit.secondaryLineCap(duetSource != null));
            text.setEllipsize(TextUtils.TruncateAt.END);
        }
        return row;
    }

    private void applyNativeTypeface(View view, boolean lineLevel) {
        if (view instanceof TextView) ((TextView) view).setTypeface(nativeTypeface);
        if (view instanceof com.spotifyplusplus.lyrics.SpicyAnimatedTextView) {
            com.spotifyplusplus.lyrics.SpicyAnimatedTextView text =
                    (com.spotifyplusplus.lyrics.SpicyAnimatedTextView) view;
            text.setSoftSweep(lineLevel);
            text.setSentenceGradientBase(!lineLevel);
        }
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            applyNativeTypeface(((ViewGroup) view).getChildAt(i), lineLevel);
    }

    private static void center(View view) {
        if (view instanceof TextView) ((TextView) view).setGravity(Gravity.CENTER);
        if (view instanceof LinearLayout) ((LinearLayout) view).setGravity(Gravity.CENTER);
        if (view instanceof FlexboxLayout) ((FlexboxLayout) view).setJustifyContent(JustifyContent.CENTER);
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++) center(((ViewGroup) view).getChildAt(i));
    }

    private boolean fits(AppliedLine value, int size, int width, int height) {
        AppliedLine trial = slice(value, 0, value.text.length());
        View row = build(trial, size);
        row.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        row.layout(0, 0, width, row.getMeasuredHeight());
        boolean fits = row.getMeasuredHeight() <= height && (mainFits(
                row instanceof ViewGroup && ((ViewGroup) row).getChildCount() > 0 ? ((ViewGroup) row).getChildAt(0) : row, width));
        LyricsLineViewState.clear(trial, stage, null);
        return fits;
    }

    /** Both duet columns must fit inside their own half of the surface at the same text size. */
    private boolean fitsDuet(AppliedLine primary, AppliedLine companion, int size, int width, int height) {
        int column = Math.max(1, width / 2);
        return fits(primary, size, column, height) && fits(companion, size, column, height);
    }

    /** One duet column owns exactly one mounted row so the renderer can animate it alone. */
    private LinearLayout componentColumn(View content) {
        LinearLayout column = new LinearLayout(getContext());
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER);
        column.addView(content, new LinearLayout.LayoutParams(-1, -2));
        return column;
    }

    private boolean mainFits(View view, int width) {
        if (view.getMeasuredWidth() > width) return false;
        if (view instanceof com.spotifyplusplus.lyrics.GlowFlexbox
                && ((com.spotifyplusplus.lyrics.GlowFlexbox) view).sentenceVisualLineCount() > 3) return false;
        if (view instanceof TextView) {
            TextView text = (TextView) view;
            android.text.Layout layout = text.getLayout();
            if (layout != null && layout.getLineCount() > 0) {
                if (layout.getLineCount() > Math.min(creditOutro ? 12 : 3, text.getMaxLines())) return false;
                if (layout.getLineEnd(layout.getLineCount() - 1) < text.getText().length()) return false;
                for (int i = 0; i < layout.getLineCount(); i++) if (layout.getLineWidth(i) > width + 1) return false;
            }
        }
        if (view instanceof FlexboxLayout && ((FlexboxLayout) view).getFlexLines().size() > 3) return false;
        if (view instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) view).getChildCount(); i++)
            if (!mainFits(((ViewGroup) view).getChildAt(i), width)) return false;
        return true;
    }

    static String contentSignature(AppliedLine line) {
        StringBuilder key = new StringBuilder();
        key.append(line.text).append('\0').append(line.romanizedText).append('\0').append(line.translatedText)
                .append(':').append(line.startMs).append(':').append(line.endMs).append(':').append(line.syntheticWords);
        for (SyllableSegment word : line.words) key.append('\0').append(word.text).append('\0').append(word.romanizedText)
                .append(':').append(word.startMs).append(':').append(word.endMs).append(':').append(word.canonicalStartCp)
                .append(':').append(word.canonicalEndCp).append(':').append(word.boundaryAfter);
        if (line.displayLayoutGroups != null) for (DisplayLayoutGroup group : line.displayLayoutGroups)
            key.append("|group:").append(group.start).append(':').append(group.end);
        return key.toString();
    }

    static int sourceOffset(AppliedLine line, long position) {
        int count = line.text.codePointCount(0, line.text.length());
        if (count == 0) return 0;
        float progress = com.spotifyplusplus.lyrics.SentenceGradientPlanner.sourceProgress(line, position);
        return line.text.offsetByCodePoints(0, Math.min(count - 1, (int) (count * progress)));
    }

    static AppliedLine slice(AppliedLine source, int start, int end) {
        AppliedLine line = new AppliedLine();
        line.text = source.text.substring(start, end);
        line.startMs = source.startMs; line.endMs = source.endMs; line.totalMs = source.totalMs;
        line.romanizedText = source.romanizedText; line.translatedText = source.translatedText;
        line.syntheticWords = source.syntheticWords;
        line.gradientSource = source.gradientSource == null ? source : source.gradientSource;
        line.smoothSentenceGradient = true;
        int origin = source.gradientSource == null ? 0 : source.gradientStartCp;
        line.gradientStartCp = origin + source.text.codePointCount(0, start);
        line.gradientEndCp = origin + source.text.codePointCount(0, end);
        if (source.displayLayoutGroups != null) {
            line.displayLayoutGroups = new ArrayList<>();
            for (DisplayLayoutGroup group : source.displayLayoutGroups) {
                int from = Math.max(start, group.start), to = Math.min(end, group.end);
                if (from < to) line.displayLayoutGroups.add(new DisplayLayoutGroup(
                        from - start, to - start, group.kind, group.keepTogether, group.confidence));
            }
        }
        for (SyllableSegment original : source.words) {
            int from = source.text.offsetByCodePoints(0, original.canonicalStartCp);
            int to = source.text.offsetByCodePoints(0, original.canonicalEndCp);
            from = Math.max(from, start); to = Math.min(to, end);
            if (from >= to) continue;
            SyllableSegment word = SyllableSegment.copyOf(original);
            word.text = source.text.substring(from, to); word.sourceText = word.text;
            word.canonicalStartCp = source.text.codePointCount(start, from);
            word.canonicalEndCp = source.text.codePointCount(start, to);
            line.words.add(word);
        }
        return line;
    }

    @SuppressWarnings("deprecation")
    private static AppliedLine decode(Bundle value, boolean stress) {
        AppliedLine line = new AppliedLine();
        line.text = value.getString("line", ""); line.romanizedText = value.getString("romanized", "");
        line.translatedText = value.getString("secondary", "");
        line.startMs = value.getLong("lineStartMs"); line.endMs = value.getLong("lineEndMs");
        line.totalMs = Math.max(1, line.endMs - line.startMs);
        int[] groups = value.getIntArray("layoutGroups");
        if (groups != null) {
            AutoSurfaceFit.validateGroups(line.text, groups);
            line.displayLayoutGroups = new ArrayList<>();
            for (int i = 0; i < groups.length; i += 2) line.displayLayoutGroups.add(
                    new DisplayLayoutGroup(groups[i], groups[i + 1], "transport", true, 1));
        }
        line.syntheticWords = value.getBoolean("lineLevelSync");
        if (stress) {
            StringBuilder text = new StringBuilder("SYNTHETIC STRESS · ");
            while (text.length() < 500) text.append("large words 日本語 한국어 العربية हिन्दी tiếng Việt 🎵 ");
            line.text = text.substring(0, 500); line.syntheticWords = true; line.displayLayoutGroups = null;
            line.romanizedText = "Synthetic reading text"; line.translatedText = "Synthetic translation";
            return line;
        }
        if ("note".equals(value.getString("presentation", "note")) || line.text.isEmpty()) {
            line.text = "note".equals(value.getString("presentation", "note")) ? "♪" : "•••"; line.romanizedText = ""; line.translatedText = "";
            if ("note".equals(value.getString("presentation", "note"))) {
                line.startMs = 0; line.endMs = 1; line.totalMs = 1;
            }
            return line;
        }
        ArrayList<Bundle> words = value.getParcelableArrayList("words");
        int cursor = 0;
        if (words != null && AutoWordCoverage.withinLimit(words.size())) for (Bundle item : words) {
            String text = item.getString("text", "");
            int from = item.getInt("sourceStart", -1), to = item.getInt("sourceEnd", -1);
            if (from < 0 || to <= from || to > line.text.length()) { from = line.text.indexOf(text, cursor); to = from + text.length(); }
            if (from < 0 || to <= from || to > line.text.length()) continue;
            if (from > 0 && Character.isLowSurrogate(line.text.charAt(from))
                    || to < line.text.length() && Character.isLowSurrogate(line.text.charAt(to))) continue;
            SyllableSegment word = new SyllableSegment(); word.text = text; word.sourceText = text;
            word.romanizedText = item.getString("romanized", "");
            word.startMs = item.getLong("startMs"); word.endMs = item.getLong("endMs"); word.totalMs = Math.max(1, word.endMs - word.startMs);
            word.boundaryAfter = item.getBoolean("boundaryAfter"); word.partOfWord = !word.boundaryAfter;
            word.canonicalStartCp = line.text.codePointCount(0, from); word.canonicalEndCp = line.text.codePointCount(0, to);
            line.words.add(word); cursor = to;
        }
        AutoWordCoverage.fallbackIfIncomplete(line);
        return line;
    }

    static Bundle selectNext(Bundle value, Bundle next) {
        Bundle selected = new Bundle(value);
        // Accept row keys only, including when a host supplies an older full-default next packet.
        Bundle row = new Bundle(next);
        for (String key : new ArrayList<>(row.keySet()))
            if (!AutoPrototypeProvider.isRowKey(key)) row.remove(key);
        selected.putAll(row);
        // The prefetched companion replaces the current one; a solo next row clears a stale duet.
        Bundle duet = next.getBundle("duet");
        if (duet != null) selected.putBundle("duet", new Bundle(duet));
        else selected.remove("duet");
        return selected;
    }

    static String sampleKey(Bundle value) {
        if (value == null) return "";
        Bundle row = value;
        Bundle next = value.getBundle("next");
        if (!value.getBoolean("stress") && next != null
                && AutoPrototypePolicy.position(value.getLong("positionMs"), value.getLong("sampledAt"),
                        value.getBoolean("playing"), value.getDouble("playbackRate", 1d), SystemClock.elapsedRealtime()) >= value.getLong("nextAtMs")) row = next;
        return value.getInt("generation") + ":" + value.getString("trackUri", "")
                + ":" + row.getInt("lineIndex", -1) + ":" + contentSignature(decode(row, value.getBoolean("stress")))
                + ":" + row.getString("presentation", "") + ":" + value.getBoolean("stress")
                + ":" + AutoDisplaySettings.signature(value) + ":credit:" + value.getStringArrayList("creditLabels")
                + ":" + value.getStringArrayList("creditUrls") + ":writers:" + value.getString("creditWriters", "")
                + ":outro:" + value.getBoolean("creditOutroVisible");
    }

    private static CharSequence creditText(Bundle value, String separator) {
        return AutoResponseCredit.text(value.getString("creditWriters", ""), value.getStringArrayList("creditLabels"), separator);
    }

    boolean creditVisibleFor(int generation, String trackUri) {
        View content = mainContent(rowHost);
        return active && creditOutro && getAlpha() > 0f && content != null && content.getAlpha() > 0f
                && content.getWidth() > 0 && content.getHeight() > 0
                && sample != null && AutoPrototypePolicy.sameSession(generation, trackUri,
                        sample.getInt("generation"), sample.getString("trackUri", ""));
    }

    public Bundle metrics() {
        Bundle result = new Bundle(); result.putString("renderer", "Spicy mounted row");
        result.putLong("transitionCount", transitions); result.putInt("mountedHosts", stage.getChildCount());
        result.putString("transition", "Fade 130ms out / 210ms in"); result.putBoolean("transitionActive", fadeStarted != 0);
        result.putInt("targetFps", 30); result.putBoolean("bounce", config.wordBounceEnabled || config.appleLift);
        result.putInt("fontSp", fontSp); result.putInt("page", page + 1); result.putInt("pages", pages.size());
        result.putLong("artworkFades", artworkFades); result.putBoolean("artworkFadeActive", artwork != null);
        result.putBoolean("entranceActive", entranceStarted != 0);
        result.putString("lineGradient", "Left to right through visual lines");
        result.putBoolean("interlude", interlude);
        result.putBoolean("duet", duetActive);
        result.putInt("duetColumns", duetActive ? 2 : 1);
        result.putLong("duetTransitions", duetTransitions);
        result.putLong("repeatedLineReuses", repeatedLineReuses);
        // Word-by-word fill needs syllable timing; line-level rows animate as one block instead.
        result.putBoolean("wordAnimation", source != null && !source.syntheticWords);
        result.putBoolean("creditVisible", creditOutro);
        result.putBoolean("creditOutro", creditOutro);
        result.putString("presentation", creditOutro ? "Response credit" : musicNote ? "Static music note" : interlude ? "Interlude dots" : "Synced lyric");
        result.putString("fontFamily", fontFamily); result.putInt("fontWeight", 400);
        result.putLong("localBoundarySwitches", localBoundarySwitches);
        result.putLong("lastBoundaryLateMs", lastBoundaryLateMs);
        result.putBoolean("lineSynced", source != null && source.syntheticWords);
        result.putBoolean("noFit", planned && pages.isEmpty());
        View main = mainContent(rowHost);
        result.putBoolean("mainMounted", main != null);
        result.putFloat("mainAlpha", main == null ? 0f : main.getAlpha());
        result.putInt("mainWidth", main == null ? 0 : main.getWidth());
        result.putInt("mainHeight", main == null ? 0 : main.getHeight());
        result.putInt("sourceCharacters", source == null ? 0 : source.text.length());
        result.putInt("sourceWords", source == null ? 0 : source.words.size());
        result.putBoolean("secondaryRows", showSecondary);
        result.putString("displayPolicy", AutoSurfaceFit.secondaryAllowed(String.valueOf(getTag())) ? "Full with fitting secondary rows" : "Main only");
        result.putLong("frameCount", frames); result.putBoolean("syntheticStress", stress);
        result.putDouble("drawMeanMs", frames == 0 ? 0 : totalNanos / 1_000_000.0 / frames); result.putDouble("drawMaxMs", maxNanos / 1_000_000.0);
        return result;
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0 && (w != oldw || h != oldh))
            AndroidAutoPrototype.surfaceLayoutChanged(String.valueOf(getTag()));
        pages = new ArrayList<>(); page = -1; planned = false;
        showSecondary = AutoSurfaceFit.secondaryAllowed(String.valueOf(getTag())); render(1f / 30f); schedule();
    }
    @Override protected void onMeasure(int width, int height) {
        super.onMeasure(fill(width), fill(height));
    }
    private static int fill(int spec) {
        return MeasureSpec.getMode(spec) == MeasureSpec.AT_MOST ? MeasureSpec.makeMeasureSpec(MeasureSpec.getSize(spec), MeasureSpec.EXACTLY) : spec;
    }
    private boolean immediateEntrance() {
        return sample != null && AutoLyricPresentation.immediateEntrance(sample.getBoolean("hasSyncedLyrics"),
                sample.getLong("firstVocalStartMs", Long.MAX_VALUE), position());
    }
    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (Motion.animationsEnabled() && !immediateEntrance()) entranceStarted = -1;
        schedule();
    }
    @Override protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (!immediateEntrance() && artworkFadeStarted == 0 && "player-full".equals(getTag()) && Motion.animationsEnabled()) {
            artwork = AutoArtworkTransition.take(this);
            if (artwork != null) { artworkFadeStarted = SystemClock.elapsedRealtime(); artworkFades++; schedule(); }
        }
    }
    @Override protected void onDetachedFromWindow() {
        stop();
        if (mounted != null) LyricsLineViewState.clear(mounted, rowHost, old -> LyricsLineViewState.invalidate(old, styles));
        if (duetMounted != null) LyricsLineViewState.clear(duetMounted, duetRight, old -> LyricsLineViewState.invalidate(old, styles));
        mounted = null; duetMounted = null; duetLeft = null; duetRight = null; duetActive = false;
        stage.removeAllViews(); rowHost = null; page = -1;
        document.appliedLines.clear(); duetDocument.appliedLines.clear();
        artwork = null;
        super.onDetachedFromWindow();
    }
    @Override protected void dispatchDraw(Canvas canvas) {
        long start = System.nanoTime();
        if ("player".equals(getTag())) AndroidAutoPrototype.playerDrawn();
        if (artwork == null) {
            if (entranceStarted == -1) entranceStarted = SystemClock.elapsedRealtime();
            float alpha = entranceStarted == 0 ? 1f : Math.min(1f,
                    (SystemClock.elapsedRealtime() - entranceStarted) / (float) Math.max(210, Motion.dur(210)));
            int layer = canvas.saveLayerAlpha(0, 0, getWidth(), getHeight(), Math.round(255 * alpha));
            super.dispatchDraw(canvas); canvas.restoreToCount(layer);
            if (alpha >= 1f) entranceStarted = 0;
        }
        else {
            long elapsed = SystemClock.elapsedRealtime() - artworkFadeStarted;
            int out = Math.max(300, Motion.dur(300)), in = Math.max(210, Motion.dur(210));
            float incoming = Math.max(0f, Math.min(1f, elapsed / (float) in));
            int layer = canvas.saveLayerAlpha(0, 0, getWidth(), getHeight(), Math.round(255 * incoming));
            super.dispatchDraw(canvas); canvas.restoreToCount(layer);
            artworkPaint.setAlpha(Math.round(255 * Math.max(0f, 1f - elapsed / (float) out)));
            canvas.drawBitmap(artwork, 0, 0, artworkPaint);
            if (elapsed >= Math.max(out, in)) artwork = null;
        }
        long duration = System.nanoTime() - start; frames++; totalNanos += duration; maxNanos = Math.max(maxNanos, duration);
    }
}
