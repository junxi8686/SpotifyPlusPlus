package com.spotifyplusplus.lyrics;

import java.text.Normalizer;
import java.util.Locale;

import static com.spotifyplusplus.lyrics.LyricUtils.isBlank;

/**
 * Shared display-surface deduplication for transliteration and translation lines.
 *
 * <p>Compares flattened text (NFKC, lowercase, without whitespace, punctuation, or symbols) so a
 * secondary line that differs from the main line only in case, spacing, or punctuation is
 * suppressed at display time without mutating stored layer artifacts.
 *
 * <p>This port carries the decision core only ({@link #flatten(String)} and
 * {@link #sameText(String, String)}): those are the two calls this tree's romanization path needs.
 * The upstream surface helpers ({@code mainText}, {@code rawReading}, {@code reading},
 * {@code visibleReading}, {@code translation}) read {@link AppliedLine} row state that is composed
 * in the render/hook layer here, so carrying them without a caller would be dead code; they come
 * back with the render layer, on top of the same flattening rule.
 */
public final class SecondaryDisplayText {
    private SecondaryDisplayText() {
    }

    /** Flattens text for display deduplication: NFKC, lowercase, alphanumeric/letter content only. */
    public static String flatten(String value) {
        if (value == null || value.isEmpty()) return "";
        String normalized = Normalizer.isNormalized(value, Normalizer.Form.NFKC)
                ? value : Normalizer.normalize(value, Normalizer.Form.NFKC);
        String lower = normalized.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length();) {
            int cp = lower.codePointAt(i);
            i += Character.charCount(cp);
            if (isIgnoredForComparison(cp)) continue;
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    /** True when two texts are equal after ignoring case, whitespace, punctuation, and symbols. */
    public static boolean sameText(String a, String b) {
        if (isBlank(a) || isBlank(b)) return isBlank(a) && isBlank(b);
        return flatten(a).equals(flatten(b));
    }

    private static boolean isIgnoredForComparison(int cp) {
        if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) return true;
        switch (Character.getType(cp)) {
            case Character.CONNECTOR_PUNCTUATION:
            case Character.DASH_PUNCTUATION:
            case Character.START_PUNCTUATION:
            case Character.END_PUNCTUATION:
            case Character.INITIAL_QUOTE_PUNCTUATION:
            case Character.FINAL_QUOTE_PUNCTUATION:
            case Character.OTHER_PUNCTUATION:
            case Character.MATH_SYMBOL:
            case Character.CURRENCY_SYMBOL:
            case Character.MODIFIER_SYMBOL:
            case Character.OTHER_SYMBOL:
            case Character.SPACE_SEPARATOR:
            case Character.LINE_SEPARATOR:
            case Character.PARAGRAPH_SEPARATOR:
            case Character.CONTROL:
            case Character.FORMAT:
                return true;
            default:
                return false;
        }
    }
}
