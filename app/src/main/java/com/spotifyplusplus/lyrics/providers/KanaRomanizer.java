package com.spotifyplusplus.lyrics.providers;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Romanises Japanese kana and folds Latin diacritics, so a catalogue that spells a title in kana
 * and a catalogue that spells the same title in romaji can be compared.
 *
 * <p>Why this exists: a track on Spotify is often titled in romaji ("Seisyunnoākaibu") while the
 * lyric catalogue has it in kana or kanji ("青春のアーカイブ"). Without a shared spelling the title
 * comparison returns NONE, the hit scores 7.4 against an 11 point threshold, and the whole source is
 * refused - which is what the device log showed for a Japanese release. Folding macrons and
 * romanising kana fixes the half of that case which needs no dictionary; kanji still needs a
 * reading, and {@link JapaneseTitleReading} supplies one when the reading engine is already loaded.
 *
 * <p>Deterministic and allocation-light: a table lookup per character, no regex on the hot path.
 */
final class KanaRomanizer {

    private KanaRomanizer() {
    }

    /** Katakana and hiragana to romaji, in the Hepburn spelling most catalogues use. */
    private static final Map<Character, String> KANA = new HashMap<>();

    static {
        put("あいうえお", "a", "i", "u", "e", "o");
        put("かきくけこ", "ka", "ki", "ku", "ke", "ko");
        put("さしすせそ", "sa", "shi", "su", "se", "so");
        put("たちつてと", "ta", "chi", "tsu", "te", "to");
        put("なにぬねの", "na", "ni", "nu", "ne", "no");
        put("はひふへほ", "ha", "hi", "fu", "he", "ho");
        put("まみむめも", "ma", "mi", "mu", "me", "mo");
        put("やゆよ", "ya", "yu", "yo");
        put("らりるれろ", "ra", "ri", "ru", "re", "ro");
        put("わをん", "wa", "o", "n");
        put("がぎぐげご", "ga", "gi", "gu", "ge", "go");
        put("ざじずぜぞ", "za", "ji", "zu", "ze", "zo");
        put("だぢづでど", "da", "ji", "zu", "de", "do");
        put("ばびぶべぼ", "ba", "bi", "bu", "be", "bo");
        put("ぱぴぷぺぽ", "pa", "pi", "pu", "pe", "po");
        put("ぁぃぅぇぉ", "a", "i", "u", "e", "o");
        put("ゃゅょ", "ya", "yu", "yo");
        put("っ", "", null, null, null, null);
        put("ー", "", null, null, null, null);
        put("ゔ", "vu", null, null, null, null);
    }

    private static void put(String kana, String... romaji) {
        for (int i = 0; i < kana.length() && i < romaji.length; i++) {
            if (romaji[i] != null) KANA.put(kana.charAt(i), romaji[i]);
        }
    }

    /** True when the text carries kana, i.e. a reading can change how it is spelled. */
    static boolean hasKana(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x3041 && c <= 0x309F) || (c >= 0x30A1 && c <= 0x30FF)) return true;
        }
        return false;
    }

    /** True when the text carries a CJK ideograph, i.e. a kana-only romanisation cannot read it. */
    static boolean hasKanji(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) return true;
        }
        return false;
    }

    /**
     * Katakana to hiragana, so one table serves both scripts.
     */
    static String toHiragana(String text) {
        if (text == null) return "";
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c >= 0x30A1 && c <= 0x30F6) c = (char) (c - 0x60);
            out.append(c);
        }
        return out.toString();
    }

    /**
     * Romaji spelling of the kana in {@code text}; kanji and everything else pass through.
     *
     * <p>Small tsu doubles the next consonant, the long-vowel mark is dropped, and ん becomes
     * {@code n} - the conventions catalogues actually print.
     */
    static String romanizeKana(String text) {
        if (text == null || text.isEmpty()) return "";
        String hira = toHiragana(text);
        StringBuilder out = new StringBuilder(hira.length() * 2);
        boolean doubleNext = false;
        for (int i = 0; i < hira.length(); i++) {
            char c = hira.charAt(i);
            if (c == 'っ') {
                doubleNext = true;
                continue;
            }
            String romaji = KANA.get(c);
            if (romaji == null) {
                out.append(c);
                doubleNext = false;
                continue;
            }
            if (doubleNext && !romaji.isEmpty()) {
                out.append(romaji.charAt(0));
                doubleNext = false;
            }
            out.append(romaji);
        }
        return out.toString();
    }

    /**
     * Folds the diacritics catalogues disagree about: macrons, acute accents on vowels, and the
     * apostrophe that separates ん from a following vowel.
     */
    static String foldLatin(String text) {
        if (text == null) return "";
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder out = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            switch (c) {
                case 'ā': case 'á': case 'à': case 'â': case 'ä': out.append('a'); break;
                case 'ī': case 'í': case 'ì': case 'î': case 'ï': out.append('i'); break;
                case 'ū': case 'ú': case 'ù': case 'û': case 'ü': out.append('u'); break;
                case 'ē': case 'é': case 'è': case 'ê': case 'ë': out.append('e'); break;
                case 'ō': case 'ó': case 'ò': case 'ô': case 'ö': out.append('o'); break;
                default: out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * The comparable spelling of a title: kana romanised, Latin diacritics folded, everything that
     * is not a letter or digit removed. Two titles that mean the same thing but were written in
     * different scripts collapse onto the same string only when the reading was available; the
     * caller compares the folded forms and, when one side still holds kanji, asks for a reading.
     */
    static String comparable(String text) {
        if (text == null || text.isEmpty()) return "";
        String romanised = romanizeKana(text);
        String folded = foldLatin(romanised);
        StringBuilder out = new StringBuilder(folded.length());
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            if (Character.isLetterOrDigit(c)) out.append(c);
        }
        return out.toString();
    }
}
