package com.spotifyplusplus.settings.panel;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import com.spotifyplusplus.Settings;
import com.spotifyplusplus.SettingsStore;
import com.spotifyplusplus.lyrics.language.MandarinReadings;
import com.spotifyplusplus.settings.values.ChineseMode;
import com.spotifyplusplus.ui.PanelDialog;
import com.spotifyplusplus.ui.PanelPickerPopup;
import com.spotifyplusplus.ui.SettingsUiStrings;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One page for the Chinese reading: the reading itself, its spelling style, and the tone switch.
 *
 * <p>Ported from upstream v2.4 {@code settings/panel/ReadingSettingsPage} and re-shaped onto this
 * tree's dialog primitives: rows open an anchored picker and write through immediately, which is
 * how every other row of this panel commits, instead of upstream's single Save button.
 * {@link ChineseReadingSelection} still owns the draft, because the mode and the style are two
 * controls over one stored setting: {@code pinyin} plus eza式 is stored as {@code pinyin-eza}.
 */
final class ReadingSettingsPage {
    /** What the page needs from the panel: values, text, and the one write path. */
    interface Host {
        SettingsStore store();

        SettingsUiStrings strings();

        /** Writes one stored value and lets the panel decide what to rebuild. */
        void writeReading(Settings.StringSetting setting, String value);

        void writeReading(Settings.Setting<Boolean> setting, boolean value);
    }

    /** The modes the page offers directly; the two eza labels live on the style row. */
    private static final ChineseMode[] MODES = {
            ChineseMode.AUTO, ChineseMode.PINYIN, ChineseMode.JYUTPING, ChineseMode.OFF, ChineseMode.CYCLE
    };

    private final Host host;
    private final Context context;
    private final SettingsUiStrings strings;
    private final SettingsStore store;
    private final ChineseReadingSelection selection;
    private final PanelDialog dialog;
    private TextView modeView;
    private TextView styleView;
    private View styleRow;

    private ReadingSettingsPage(Host host, Context context) {
        this.host = host;
        this.context = context;
        this.strings = host.strings();
        this.store = host.store();
        this.selection = new ChineseReadingSelection(store.get(Settings.CHINESE_MODE),
                MandarinReadings.available());
        this.dialog = new PanelDialog(context, strings.setting(Settings.CHINESE_MODE));
    }

    static void open(Host host, Context context) {
        new ReadingSettingsPage(host, context).show();
    }

    private void show() {
        modeView = dialog.selector(strings.get("settings_reading_chinese", "Chinese"),
                modeLabel(selection.mode()), strings.get("settings_reading_chinese", "Chinese"),
                this::pickMode);
        styleView = dialog.selector(strings.get("settings_reading_style", "Reading style"),
                styleLabel(), strings.get("settings_reading_style", "Reading style"),
                this::pickStyle);
        styleRow = dialog.selectorAnchor(styleView);
        syncRows();
        final boolean tones = Boolean.TRUE.equals(store.get(Settings.CHINESE_TONES));
        dialog.switchChoice(strings.setting(Settings.CHINESE_TONES), tones,
                Settings.CHINESE_TONES.key, null, value -> {
                    if (value != tones) {
                        host.writeReading(Settings.CHINESE_TONES, value);
                    }
                });
        dialog.secondary(strings.get("settings_reading_close", "Close"), null);
        dialog.show();
    }

    // --- renderer ---

    /** The row's value: the language when it names one, otherwise the mode's own label. */
    private String modeLabel(ChineseMode mode) {
        switch (mode) {
            case PINYIN: return strings.get("settings_reading_mandarin", "Mandarin");
            case JYUTPING: return strings.get("settings_reading_cantonese", "Cantonese");
            case CYCLE: return label(mode) + "\n" + strings.get("settings_reading_hidden", "Hidden");
            default: return label(mode);
        }
    }

    private String styleLabel() {
        if (selection.usesEza()) return label(selection.selected());
        String standard = strings.get("settings_reading_standard", "Standard");
        // eza式 Mandarin reads through the language model pack; without it the row keeps the
        // Standard spelling, so the reason is stated where the style is chosen.
        return selection.offersEza() ? standard
                : standard + " · " + strings.get("settings_reading_pack_required", "Language pack required");
    }

    private String label(ChineseMode mode) {
        return strings.option((Settings.StringSetting) Settings.CHINESE_MODE, mode.storedLabel());
    }

    /** Off and Cycle have no spelling style, so the style row leaves the page while they hold. */
    private void syncRows() {
        if (modeView != null) modeView.setText(modeLabel(selection.mode()));
        if (styleRow != null) styleRow.setVisibility(selection.hasStyle() ? View.VISIBLE : View.GONE);
        if (styleView != null) styleView.setText(styleLabel());
        dialog.refit();
    }

    // --- pickers ---

    private void pickMode() {
        Map<String, ChineseMode> byLabel = new LinkedHashMap<>();
        List<String> labels = new ArrayList<>();
        for (ChineseMode mode : MODES) {
            String text = modeLabel(mode);
            labels.add(text);
            byLabel.put(text, mode);
        }
        PanelPickerPopup.show(context, modeView, labels, modeLabel(selection.mode()), picked -> {
            ChineseMode chosen = byLabel.get(picked);
            if (chosen == null || chosen == selection.mode()) return;
            selection.selectMode(chosen);
            refresh();
        });
    }

    private void pickStyle() {
        final String standard = strings.get("settings_reading_standard", "Standard");
        List<String> labels = new ArrayList<>();
        labels.add(standard);
        if (selection.offersEza()) labels.add(ezaLabel());
        String current = selection.usesEza() ? ezaLabel() : standard;
        PanelPickerPopup.show(context, styleView, labels, current, picked -> {
            boolean eza = picked.equals(ezaLabel()) && selection.offersEza();
            if (eza == selection.usesEza()) return;
            selection.selectEza(eza);
            refresh();
        });
    }

    private String ezaLabel() {
        return label(selection.usesEza() ? selection.selected() : ezaTarget());
    }

    /** The eza label this page would store for the current base mode. */
    private ChineseMode ezaTarget() {
        switch (selection.mode()) {
            case AUTO: return ChineseMode.AUTO_EZA;
            case JYUTPING: return ChineseMode.JYUTPING_EZA;
            default: return ChineseMode.PINYIN_EZA;
        }
    }

    /** Commits the draft as the one stored label the renderers read. */
    private void refresh() {
        String stored = selection.selected().storedLabel();
        if (!stored.equals(store.get(Settings.CHINESE_MODE))) {
            host.writeReading((Settings.StringSetting) Settings.CHINESE_MODE, stored);
        }
        syncRows();
    }
}
