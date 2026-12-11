package com.spotifyplusplus.hooks;

import com.spotifyplusplus.SpotifyTrack;
import com.spotifyplusplus.xposed.XpReflect;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The song Spotify's player state already says comes next.
 *
 * <p>The player state Spotify hands the module exposes the queue it is about to play:
 * {@code options().repeatingTrack()} tells repeat-one apart from a real next song, and
 * {@code nextTracks()} is the ordered window starting at the queue head. Only the head is read -
 * the prefetch layer speculates on exactly one track - and every accessor is reflective because
 * these are Spotify's own classes, renamed between releases.
 *
 * <p>"No next song" is a normal answer, not a failure: repeat-one, an advertisement or episode at
 * the head, a queue that has not been built yet, and a Spotify build without these accessors all
 * return null. The caller then simply does not prefetch.
 */
final class UpcomingQueueTrack {
    /** Spotify track URIs are ids of exactly 22 base62 characters. */
    private static final Pattern TRACK_URI = Pattern.compile("spotify:track:[A-Za-z0-9]{22}");
    /** Upper bound on the indexed artist keys read; Spotify's client stops at the first gap. */
    private static final int MAX_INDEXED_ARTISTS = 32;

    private UpcomingQueueTrack() {
    }

    /** The queue head as a track, or null when the queue head is unknown or not a track. */
    static SpotifyTrack next(Object playerState) {
        if (playerState == null) return null;
        try {
            Object options = XpReflect.callMethod(playerState, "options");
            if (Boolean.TRUE.equals(XpReflect.callMethod(options, "repeatingTrack"))) return null;
            Object listed = XpReflect.callMethod(playerState, "nextTracks");
            if (!(listed instanceof Iterable<?>)) return null;
            Iterator<?> tracks = ((Iterable<?>) listed).iterator();
            if (!tracks.hasNext()) return null;
            Object head = tracks.next();
            if (head == null) return null;
            Object uri = XpReflect.callMethod(head, "uri");
            if (!(uri instanceof String) || !TRACK_URI.matcher((String) uri).matches()) return null;
            Object metadata = XpReflect.callMethod(head, "metadata");
            if (!(metadata instanceof Map)) return null;
            Map<?, ?> md = (Map<?, ?>) metadata;
            return new SpotifyTrack(
                    text(md, "title"),
                    joinArtistNames(text(md, "artist_name"), md),
                    text(md, "album_title"),
                    (String) uri,
                    0L,
                    text(md, "extracted_color"),
                    0L,
                    text(md, "image_large_url"),
                    durationMs(md),
                    false);
        } catch (Throwable unavailable) {
            // Spotify's player internals are version-fragile; a queue we cannot read is a queue
            // we do not speculate on.
            return null;
        }
    }

    /**
     * Full artist credit line. The player metadata carries the main artist in "artist_name" and
     * any further credited artists in 1-based indexed keys ("artist_name:1", "artist_name:2", ...),
     * which is the same iteration Spotify's own client does. Joined with ", " to match the Now
     * Playing credit line; downstream matching already splits on commas.
     */
    static String joinArtistNames(String primary, Map<?, ?> md) {
        List<String> names = new ArrayList<>();
        if (primary != null && !primary.trim().isEmpty()) names.add(primary.trim());
        if (md != null) {
            for (int index = 1; index <= MAX_INDEXED_ARTISTS; index++) {
                String extra = text(md, "artist_name:" + index);
                if (extra == null || extra.trim().isEmpty()) break;
                String name = extra.trim();
                boolean duplicate = false;
                for (String known : names) {
                    if (known.equalsIgnoreCase(name)) {
                        duplicate = true;
                        break;
                    }
                }
                if (!duplicate) names.add(name);
            }
        }
        if (names.isEmpty()) return primary;
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < names.size(); i++) {
            if (i > 0) joined.append(", ");
            joined.append(names.get(i));
        }
        return joined.toString();
    }

    /** Metadata values arrive as strings; anything else is treated as absent. */
    private static String text(Map<?, ?> md, String key) {
        if (md == null || key == null) return null;
        Object value = md.get(key);
        return value instanceof String ? (String) value : null;
    }

    private static long durationMs(Map<?, ?> md) {
        try {
            String value = text(md, "duration_ms");
            if (value == null) value = text(md, "duration");
            if (value == null || value.isEmpty()) return 0L;
            long duration = Long.parseLong(value.replaceAll("[^0-9]", ""));
            // A bare "duration" is seconds on older builds; small millisecond values do not occur.
            return duration > 0L && duration < 10000L ? duration * 1000L : duration;
        } catch (RuntimeException invalid) {
            return 0L;
        }
    }
}
