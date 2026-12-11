package com.spotifyplusplus.lyrics.providers;

import com.spotifyplusplus.SpotifyTrack;
import com.spotifyplusplus.lyrics.LyricsDocument;
import com.spotifyplusplus.lyrics.catalog.CatalogAdapters;
import com.spotifyplusplus.lyrics.catalog.CatalogCandidate;
import com.spotifyplusplus.lyrics.catalog.CatalogSource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Reads an owner-selected TTML file before any catalog mutation.
 *
 * <p>The file is the owner's own lyrics for one track: nothing is fetched, and nothing is written
 * until {@link CatalogAdapters#buildCandidate} has produced a candidate the catalog accepts. The
 * 4 MiB ceiling is the same one a provider lyric body gets, so a picked file cannot be a cheaper
 * way into the store than a network response.
 *
 * <p>Timing is taken as authored: {@link AmllTtmlParser#parseLocal} refuses a document whose
 * timestamps it cannot express rather than rewriting them, because a local file has no second
 * source to fall back to and silently shifted times look like a broken lyric.
 */
public final class LocalLyricsImport {
    /** A picked file is bounded exactly like a provider lyric body. */
    public static final int MAX_BYTES = 4 * 1024 * 1024;

    private LocalLyricsImport() {
    }

    /**
     * Parses one picked TTML stream for {@code track}.
     *
     * @throws Exception when the stream is too large, the track has no catalog id, the XML is not
     *                   usable TTML, or it carries no lyric line
     */
    public static CatalogCandidate read(SpotifyTrack track, InputStream input, long now)
            throws Exception {
        if (input == null) throw new IllegalArgumentException("Could not read TTML file");
        String raw = readBounded(input);
        String id = CatalogSource.bareTrackId(track == null ? "" : track.uri);
        if (id.isEmpty()) throw new IllegalArgumentException("Unsupported track");
        LyricsDocument doc = AmllTtmlParser.parseLocal(raw, id, track.duration);
        doc.fetchSource = "local_ttml";
        doc.provider = "Local";
        CatalogCandidate candidate = CatalogAdapters.buildCandidate(CatalogSource.SourceId.LOCAL,
                track, doc, CatalogSource.MatchMethod.USER_IMPORT, "ttml", raw, 1, now);
        if (candidate == null) throw new IllegalArgumentException("TTML has no usable lyrics");
        return candidate;
    }

    /** Decodes UTF-8 up to {@link #MAX_BYTES}; a longer stream is refused before it is parsed. */
    static String readBounded(InputStream input) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[64 * 1024];
        int read;
        while ((read = input.read(buffer)) > 0) {
            if (out.size() + read > MAX_BYTES) {
                throw new IllegalArgumentException("TTML file is larger than 4 MiB");
            }
            out.write(buffer, 0, read);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}
