package com.spotifyplusplus.settings.panel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure list rules for the AI model picker.
 *
 * <p>No Android types live here, so the two rules that decide what the owner can reach — which
 * ids are offered, and which typed id is worth a row of its own — are readable and checkable
 * without a dialog.
 */
final class AiModelChoices {
    private AiModelChoices() {
    }

    /**
     * The current model first, then the discovered ids in their own order, without blanks or
     * repeats.
     *
     * <p>Current first because the row the owner opened is the one they are most likely looking
     * for, and a proxy can list a hundred ids where the stored one sits alphabetically last.
     */
    static List<String> ordered(List<String> discovered, String current) {
        Set<String> ids = new LinkedHashSet<>();
        if (current != null && !current.trim().isEmpty()) ids.add(current.trim());
        if (discovered != null) {
            for (String id : discovered) {
                if (id != null && !id.trim().isEmpty()) ids.add(id.trim());
            }
        }
        return new ArrayList<>(ids);
    }

    /**
     * The typed id the picker offers to use as is, or {@code ""} when the query is blank or names
     * a listed model exactly.
     *
     * <p>A proxy's model list can omit a model it still serves, and a gateway can route an id the
     * list never mentions, so a typed id is always usable. A query with a space in it is not an
     * id — it is a search phrase, and offering it as a model would be offering a request that
     * cannot work.
     */
    static String typedChoice(String query, Collection<String> listed) {
        String typed = query == null ? "" : query.trim();
        if (typed.isEmpty() || typed.contains(" ")) return "";
        return listed != null && listed.contains(typed) ? "" : typed;
    }

    /** Case-insensitive substring match over the model id, the search the picker does. */
    static boolean matches(String query, String id) {
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return true;
        String name = id == null ? "" : id.toLowerCase(Locale.ROOT);
        return name.contains(needle);
    }
}
