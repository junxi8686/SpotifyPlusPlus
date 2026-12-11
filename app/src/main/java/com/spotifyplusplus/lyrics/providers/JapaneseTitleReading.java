package com.spotifyplusplus.lyrics.providers;

import com.atilika.kuromoji.unidic.Token;
import com.atilika.kuromoji.unidic.Tokenizer;
import com.spotifyplusplus.lyrics.language.JapaneseReadingEngine;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cross-script comparison for Japanese titles: a Spotify track titled in romaji against a catalogue
 * entry written in kana or kanji.
 *
 * <p>Why: on device, a Japanese release was titled {@code Seisyunnoākaibu} by Spotify and
 * {@code 青春のアーカイブ} by the provider. Every raw comparison in {@link TrackMatchScorer} misses,
 * the hit scores 7.4 against an 11 point threshold, and the whole source is refused - the log line
 * reads {@code title=NONE artist=NONE total=7.4 need=11.0 accepted=false}. Romanising both sides
 * through their readings makes them the same string.
 *
 * <p>Readings need the Kuromoji dictionary, which is optional in this build. When it is absent the
 * class still handles kana against romaji, and returns {@code null} rather than guessing for kanji.
 * Results are cached: a search asks the same handful of titles many times, and tokenising is not
 * cheap.
 */
final class JapaneseTitleReading {

    private JapaneseTitleReading() {
    }

    /** Title readings, small and bounded: one search touches a few dozen names at most. */
    private static final Map<String, String> CACHE = new LinkedHashMap<String, String>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
            return size() > 256;
        }
    };

    /**
     * The comparison tier for two titles that failed the plain rules, or {@code null} when this
     * class has nothing to add (no kana and no kanji on either side).
     */
    static TrackMatchScorer.Tier compare(String a, String b) {
        if (a == null || b == null) return null;
        boolean japaneseA = KanaRomanizer.hasKana(a) || KanaRomanizer.hasKanji(a);
        boolean japaneseB = KanaRomanizer.hasKana(b) || KanaRomanizer.hasKanji(b);
        if (!japaneseA && !japaneseB) return null;

        String ra = romaji(a);
        String rb = romaji(b);
        if (ra.isEmpty() || rb.isEmpty()) return null;
        if (ra.equals(rb)) return TrackMatchScorer.Tier.VERY_HIGH;
        if (ra.length() >= 3 && rb.length() >= 3
                && (ra.contains(rb) || rb.contains(ra))) {
            return TrackMatchScorer.Tier.HIGH;
        }
        double similarity = overlap(ra, rb);
        if (similarity >= 0.8d) return TrackMatchScorer.Tier.MEDIUM;
        if (similarity >= 0.6d) return TrackMatchScorer.Tier.LOW;
        return null;
    }

    /** The comparable romaji spelling, reading kanji when the dictionary is available. */
    static String romaji(String text) {
        if (text == null || text.isEmpty()) return "";
        String cached = CACHE.get(text);
        if (cached != null) return cached;
        String out = KanaRomanizer.comparable(text);
        if (KanaRomanizer.hasKanji(text)) {
            String read = readingRomaji(text);
            if (read != null && !read.isEmpty()) out = read;
        }
        CACHE.put(text, out);
        return out;
    }

    /**
     * Romanises through Kuromoji's readings. Returns {@code null} when the dictionary is not
     * loaded - a caller must not treat that as "different", only as "no evidence".
     */
    private static String readingRomaji(String text) {
        try {
            JapaneseReadingEngine engine = JapaneseReadingEngine.shared();
            if (engine == null) return null;
            Tokenizer tokenizer = engine.tokenizer();
            if (tokenizer == null) return null;
            StringBuilder reading = new StringBuilder(text.length() * 2);
            for (Token token : tokenizer.tokenize(text)) {
                String r = token.getPronunciation();
                reading.append(r == null || r.isEmpty() ? token.getSurface() : r);
            }
            return KanaRomanizer.comparable(KanaRomanizer.toHiragana(reading.toString()));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Character-overlap similarity, the same shape the scorer uses for its similarity tier. */
    private static double overlap(String a, String b) {
        java.util.Set<Character> left = new java.util.HashSet<>();
        for (int i = 0; i < a.length(); i++) left.add(a.charAt(i));
        int common = 0;
        java.util.Set<Character> right = new java.util.HashSet<>();
        for (int i = 0; i < b.length(); i++) {
            char c = b.charAt(i);
            right.add(c);
            if (left.contains(c)) common++;
        }
        int union = left.size() + right.size() - common;
        return union <= 0 ? 0d : common / (double) union;
    }
}
