package com.spotifyplusplus.settings.panel;

import android.content.Context;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;

import com.spotifyplusplus.lyrics.ai.AiModelDescriptor;
import com.spotifyplusplus.ui.PanelDialog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The model chooser: a search field over the current model and the discovered list.
 *
 * <p>It opens before discovery returns, so the stored model and the typed-id path are usable at
 * once and the list fills in place. A compatible proxy can list a hundred ids from several
 * upstreams and can omit one it still serves, so search covers the id, and any typed id can be
 * used as is. With no list at all — a failed discovery, or an endpoint whose {@code /models} is
 * empty — the typed row is the whole picker, which is the degradation the row is for.
 *
 * <p>Nothing is written here. The picker reports the id the owner tapped and the row that opened it
 * stores it, so a dismissal on the way out can never leave a half-applied choice behind.
 */
final class AiModelPicker {

    /** Everything the picker says, resolved by the caller from the panel's string table. */
    static final class Labels {
        final String title;
        final String search;
        /** One {@code %1$s}: the id as typed. */
        final String typedFormat;
        final String current;
        /** Shown when the owner has no model to choose from, and must type one. */
        final String empty;

        Labels(String title, String search, String typedFormat, String current, String empty) {
            this.title = title == null ? "" : title;
            this.search = search == null ? "" : search;
            this.typedFormat = typedFormat == null ? "%1$s" : typedFormat;
            this.current = current == null ? "" : current;
            this.empty = empty == null ? "" : empty;
        }
    }

    private final PanelDialog dialog;
    private final EditText search;
    private final TextView status;
    private final View typedRow;
    private final TextView typedLine;
    private final String currentLabel;
    private final String typedFormat;
    private final String emptyHint;
    private final String current;
    private final Consumer<String> onPick;
    /** Model id to its row, and insertion order is display order. */
    private final Map<String, View> rows = new LinkedHashMap<>();
    private String typed = "";

    AiModelPicker(Context context, Labels labels, String currentModel, Consumer<String> onPick) {
        this.current = currentModel == null ? "" : currentModel.trim();
        this.currentLabel = labels.current;
        this.typedFormat = labels.typedFormat;
        this.emptyHint = labels.empty;
        this.onPick = onPick;

        dialog = new PanelDialog(context, labels.title);
        search = dialog.field(false, "", labels.search);
        search.setImeOptions(EditorInfo.IME_ACTION_DONE);

        status = new TextView(context);
        status.setTextSize(13f);
        status.setTextColor(PanelDialog.COL_SUMMARY);
        status.setVisibility(View.GONE);
        dialog.add(status);

        for (String id : AiModelChoices.ordered(null, this.current)) addRow(id);
        typedRow = dialog.resultRow("", "", () -> pick(typed));
        typedLine = (TextView) ((ViewGroup) typedRow).getChildAt(0);
        typedRow.setVisibility(View.GONE);

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) { filter(); }
        });
        // Enter takes the only remaining choice; with several left it only closes the keyboard.
        search.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE) return false;
            View only = onlyVisibleChoice();
            if (only == null) return false;
            only.performClick();
            return true;
        });
        filter();
    }

    void show() {
        dialog.show();
    }

    boolean isShowing() {
        return dialog.isShowing();
    }

    /** Status line above the list; empty hides it, and the empty hint takes its place. */
    void status(String text) {
        String value = text == null ? "" : text.trim();
        if (value.isEmpty()) value = rows.isEmpty() ? emptyHint : "";
        status.setText(value);
        status.setVisibility(value.isEmpty() ? View.GONE : View.VISIBLE);
    }

    /** Fills the list in place, keeping the typed-id row last: matches first, then the new id. */
    void models(List<AiModelDescriptor> models) {
        List<String> ids = new ArrayList<>();
        if (models != null) {
            for (AiModelDescriptor model : models) {
                if (model != null) ids.add(model.name);
            }
        }
        for (String id : AiModelChoices.ordered(ids, current)) {
            if (!rows.containsKey(id)) addRow(id);
        }
        ViewGroup body = (ViewGroup) typedRow.getParent();
        if (body != null) {
            body.removeView(typedRow);
            body.addView(typedRow);
        }
        filter();
        if (ids.isEmpty()) status(emptyHint);
    }

    private void addRow(String id) {
        String subtitle = id.equals(current) ? currentLabel : "";
        rows.put(id, dialog.resultRow(id, subtitle, () -> pick(id)));
    }

    private void filter() {
        String query = search.getText().toString();
        typed = AiModelChoices.typedChoice(query, rows.keySet());
        typedRow.setVisibility(typed.isEmpty() ? View.GONE : View.VISIBLE);
        if (!typed.isEmpty()) typedLine.setText(typedLabel(typed));
        for (Map.Entry<String, View> row : rows.entrySet()) {
            boolean shown = AiModelChoices.matches(query, row.getKey());
            row.getValue().setVisibility(shown ? View.VISIBLE : View.GONE);
        }
    }

    /**
     * The typed row's own text. A locale file that lost the one placeholder still gets a row: the
     * id itself is the part the owner must read, so it is the fallback rather than an empty row.
     */
    private String typedLabel(String id) {
        try {
            return String.format(typedFormat, id);
        } catch (RuntimeException badFormat) {
            return id;
        }
    }

    private View onlyVisibleChoice() {
        View only = typedRow.getVisibility() == View.VISIBLE ? typedRow : null;
        for (View row : rows.values()) {
            if (row.getVisibility() != View.VISIBLE) continue;
            if (only != null) return null;
            only = row;
        }
        return only;
    }

    private void pick(String id) {
        if (id == null || id.trim().isEmpty()) return;
        if (dialog.isShowing()) dialog.dismiss();
        if (onPick != null) onPick.accept(id.trim());
    }
}
