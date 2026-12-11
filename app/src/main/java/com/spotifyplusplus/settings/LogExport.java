package com.spotifyplusplus.settings;

import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import com.spotifyplusplus.BuildStamp;
import com.spotifyplusplus.Settings;
import com.spotifyplusplus.SettingsStore;
import com.spotifyplusplus.lyrics.providers.LyricsFetchDiagnosticsState;
import com.spotifyplusplus.settings.values.AnimationStyle;

import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Writes a plain-text diagnostic snapshot into Downloads, next to the backup export.
 *
 * <p>Why a separate export: a bug report needs what the module believed at the moment it went
 * wrong - which source won, what the fetcher saw, which motion flags were on - and asking the owner
 * to read a settings screen back over chat loses all of it. This file is local only: nothing is
 * uploaded anywhere, and it contains no lyric text and no credentials.
 */
public final class LogExport {

    private static final String FOLDER = "SpotifyPlus";

    private LogExport() {
    }

    /** Export one snapshot; returns the path shown to the owner, or null when it could not be written. */
    public static String exportToDownloads(Context context, SettingsStore store) {
        if (context == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null;
        String name = "SpotifyPlus-log-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT)
                .format(new Date()) + ".txt";
        Uri uri = null;
        boolean saved = false;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
            values.put(MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER);
            values.put(MediaStore.MediaColumns.IS_PENDING, 1);
            uri = context.getContentResolver().insert(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return null;
            try (OutputStreamWriter writer = new OutputStreamWriter(
                    context.getContentResolver().openOutputStream(uri), StandardCharsets.UTF_8)) {
                writer.write(report(context, store));
            }
            ContentValues ready = new ContentValues();
            ready.put(MediaStore.MediaColumns.IS_PENDING, 0);
            context.getContentResolver().update(uri, ready, null, null);
            saved = true;
            return Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER + "/" + name;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (!saved && uri != null) {
                try {
                    context.getContentResolver().delete(uri, null, null);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** The report text. Separated so a test can assert it carries no lyric text. */
    static String report(Context context, SettingsStore store) {
        StringBuilder out = new StringBuilder(2048);
        out.append("Spotify++ diagnostic snapshot + logcat tail\n");
        out.append("Generated: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
                .format(new Date())).append('\n');
        out.append("Version: ").append(BuildStamp.VERSION).append(" (").append(BuildStamp.FULL).append(")\n");
        out.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        out.append("Spotify: ").append(packageVersion(context, "com.spotify.music")).append('\n');
        out.append('\n');

        LyricsFetchDiagnosticsState.Snapshot s = LyricsFetchDiagnosticsState.get();
        out.append("[Last lyric fetch]\n");
        out.append("source chosen: ").append(s.displayedSourceChosen()).append('\n');
        out.append("candidates seen: ").append(s.candidatesSeen).append('\n');
        out.append("provider: ").append(s.provider).append('\n');
        out.append("language: ").append(s.language).append('\n');
        out.append("type chosen: ").append(s.typeChosen).append('\n');
        out.append("cache write: ").append(s.cacheWrite ? "yes" : "no").append('\n');
        out.append('\n');

        out.append("[Motion]\n");
        out.append("animation style: ").append(style(store)).append('\n');
        out.append("load lift: ").append(flag(store, Settings.LOAD_LIFT_ANIMATION)).append('\n');
        out.append("apple lift: ").append(flag(store, Settings.APPLE_LIFT)).append('\n');
        out.append("fade passed lines: ").append(flag(store, Settings.APPLE_FADE_PASSED_LINES)).append('\n');
        out.append("line slide: ").append(flag(store, Settings.LINE_SLIDE_ANIMATION)).append('\n');
        out.append("system animations: ")
                .append(com.spotifyplusplus.ui.Motion.animationsEnabled() ? "on" : "off").append('\n');
        out.append('\n');

        out.append("[Lyrics]\n");
        out.append("translation enabled: ").append(flag(store, Settings.TRANSLATION_ENABLED)).append('\n');
        out.append("translation target: ").append(value(store, Settings.TRANSLATION_TARGET)).append('\n');
        out.append("translation backend: ").append(value(store, Settings.TRANSLATION_BACKEND)).append('\n');
        out.append("chinese mode: ").append(value(store, Settings.CHINESE_MODE)).append('\n');
        out.append("chinese characters: ")
                .append(value(store, Settings.CHINESE_CHARACTER_FORM)).append('\n');
        out.append("prefetch next song: ").append(flag(store, Settings.PREFETCH_NEXT_SONG)).append('\n');
        out.append("ai enabled: ").append(flag(store, Settings.AI_ENABLED)).append('\n');
        out.append('\n');

        out.append("[Module log]\n");
        out.append(logcatDump());
        out.append('\n');

        out.append("[Notes]\n");
        out.append("- No lyric text, tokens or credentials are recorded in this file.\n");
        out.append("- Share this file when reporting a problem; nothing is uploaded automatically.\n");
        return out.toString();
    }

    /**
     * The tail of logcat, read from inside the hooked Spotify process.
     *
     * <p>An app cannot read other apps' logs, but this module runs in Spotify's own UID, so the
     * lines it wrote - and the framework lines about that process - are readable without any
     * permission. That is what makes a real log available from a settings button: the lines the
     * owner would otherwise have to capture over adb.
     *
     * <p>Bounded twice: logcat itself is asked for a fixed number of lines, and the reader stops
     * after {@link #MAX_LOG_CHARS}. Failure is reported as a line, never thrown, because the rest
     * of the snapshot is still useful.
     */
    private static String logcatDump() {
        Process process = null;
        try {
            process = new ProcessBuilder("logcat", "-d", "-v", "time", "-t", "4000")
                    .redirectErrorStream(true).start();
            StringBuilder collected = new StringBuilder(16384);
            try (java.io.BufferedReader reader = new java.io.BufferedReader(
                    new java.io.InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    if (!relevant(line)) continue;
                    collected.append(line).append('\n');
                    if (collected.length() >= MAX_LOG_CHARS) {
                        collected.append("... (truncated)\n");
                        break;
                    }
                }
            }
            try {
                process.destroy();
            } catch (Throwable ignored) {
            }
            if (collected.length() == 0) return "(no matching lines in the current buffer)\n";
            return collected.toString();
        } catch (Throwable failure) {
            if (process != null) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                }
            }
            return "(logcat unavailable: " + failure.getClass().getSimpleName() + ")\n";
        }
    }

    /** 4k lines is already more than a bug report needs; this caps the file at a few hundred KB. */
    private static final int MAX_LOG_CHARS = 512 * 1024;

    /**
     * Lines worth keeping: this module's own tags, the loader's lines about it, storage failures,
     * and crashes. Everything else is noise from Spotify's other subsystems.
     */
    private static boolean relevant(String line) {
        if (line == null || line.isEmpty()) return false;
        return line.contains("SpicyEX")
                || line.contains("SpotifyPlus")
                || line.contains("LSPosed")
                || line.contains("SQLiteException")
                || line.contains("FATAL EXCEPTION")
                || line.contains("AndroidRuntime")
                || line.contains("spotifyplusplus");
    }

    private static String style(SettingsStore store) {
        try {
            AnimationStyle style = store.get(Settings.ANIMATION_STYLE, AnimationStyle.class);
            return style == null ? "unknown" : style.storedLabel();
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String flag(SettingsStore store, Settings.Setting<Boolean> setting) {
        try {
            return Boolean.TRUE.equals(store.get(setting)) ? "on" : "off";
        } catch (Throwable ignored) {
            return "?";
        }
    }

    private static String value(SettingsStore store, Settings.Setting<String> setting) {
        try {
            String v = store.get(setting);
            return v == null ? "" : v;
        } catch (Throwable ignored) {
            return "?";
        }
    }

    private static String packageVersion(Context context, String pkg) {
        try {
            return context.getPackageManager().getPackageInfo(pkg, 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "not installed";
        } catch (Throwable ignored) {
            return "?";
        }
    }
}
