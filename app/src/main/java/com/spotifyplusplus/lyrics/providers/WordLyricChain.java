package com.spotifyplusplus.lyrics.providers;

import java.util.List;

/**
 * Walks a search's word-synced candidates in rank order, then falls back to the top hit's line
 * lyrics. QQ Music and NetEase share this budget and order; only their fetch call differs.
 *
 * <p>The per-source budget is applied where the id list is built
 * ({@code QqSongRanker.MAX_WORD_LYRIC_ATTEMPTS}, {@code NeteaseSongRanker.MAX_WORD_LYRIC_ATTEMPTS}),
 * so this walk takes exactly the ids it is handed.
 */
final class WordLyricChain {
    interface Fetch {
        void fetch(long songId, Runnable next);
    }

    private WordLyricChain() {
    }

    static void run(List<Long> ids, Fetch fetch, Runnable lineFallback) {
        run(ids, 0, fetch, lineFallback);
    }

    private static void run(List<Long> ids, int index, Fetch fetch, Runnable lineFallback) {
        if (ids == null || index >= ids.size()) {
            lineFallback.run();
            return;
        }
        fetch.fetch(ids.get(index), () -> run(ids, index + 1, fetch, lineFallback));
    }
}
