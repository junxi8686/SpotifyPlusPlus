package com.spotifyplusplus;

import android.content.Context;

import com.spotifyplusplus.diagnostics.DiagnosticCaptureStore;
import com.spotifyplusplus.diagnostics.DiagnosticEventBuffer;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.spotifyplusplus.xposed.XpLog;

/** Privacy-safe, rate-limited diagnostics for defensive hook/cache paths. */
public final class Diagnostics {
    private static final String TAG = "[SpotifyPlusDiagnostics]";
    private static final long MIN_LOG_INTERVAL_MS = 60_000L;
    private static final Map<String, Long> LAST_LOG_AT_MS = new ConcurrentHashMap<>();
    private static volatile Context applicationContext;
    private static volatile String hyperGlowBridgeStatus = "disabled";
    private static volatile boolean runtimeHookActive;
    private static volatile boolean hookBootstrapComplete;

    private Diagnostics() {
    }

    public static void initialize(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext();
        applicationContext = app == null ? context : app;
        DiagnosticCaptureStore.state(applicationContext);
    }

    public static void markHookRuntimeActive() {
        runtimeHookActive = true;
    }

    public static void markHookBootstrapComplete() {
        hookBootstrapComplete = true;
    }

    public static boolean runtimeHookActive() {
        return runtimeHookActive;
    }

    public static boolean hookBootstrapComplete() {
        return hookBootstrapComplete;
    }

    public static void event(String component, String operation) {
        event(component, operation, null, Collections.emptyMap());
    }

    public static void event(String component, String operation, Map<String, String> safeContext) {
        event(component, operation, null, safeContext);
    }

    public static void event(String component, String operation, Throwable error,
                             Map<String, String> safeContext) {
        Context context = applicationContext;
        if (context == null) return;
        DiagnosticCaptureStore.record(context, component, operation, error, safeContext);
    }

    public static Map<String, String> context(String... keyValues) {
        return DiagnosticEventBuffer.context(keyValues);
    }

    public static void setHyperGlowBridgeStatus(String status) {
        hyperGlowBridgeStatus = DiagnosticEventBuffer.safeToken(status, 32);
    }

    public static String hyperGlowBridgeStatus() {
        return hyperGlowBridgeStatus.isEmpty() ? "unknown" : hyperGlowBridgeStatus;
    }

    public static void warn(String component, String operation, Throwable error) {
        warn(component, operation, error, null);
    }

    public static void warn(String component, String operation, Throwable error, String safeContext) {
        if (error == null) return;
        String safeComponent = sanitize(component);
        String safeOperation = sanitize(operation);
        // Storage failures name no file and no row, so the class name alone has never been enough to
        // find one. Carry the two topmost frames that belong to this module; they are code, not data.
        String where = firstOwnFrame(error);
        String operationWithWhere = where.isEmpty() ? safeOperation : safeOperation + " @ " + where;
        String key = safeComponent + "|" + operationWithWhere + "|" + error.getClass().getName();
        long now = System.currentTimeMillis();
        Long last = LAST_LOG_AT_MS.get(key);
        if (last != null && now - last < MIN_LOG_INTERVAL_MS) return;
        LAST_LOG_AT_MS.put(key, now);
        event(safeComponent, safeOperation, error, Collections.emptyMap());
        StringBuilder message = new StringBuilder(TAG)
                .append(' ')
                .append(safeComponent)
                .append('.')
                .append(safeOperation)
                .append(" failed: ")
                .append(error.getClass().getSimpleName());
        String context = sanitize(safeContext);
        if (!context.isEmpty()) message.append(" context=").append(context);
        XpLog.log(message.toString());
    }

    private static String sanitize(String value) {
        if (value == null) return "";
        String stripped = value.replaceAll("[\\r\\n\\t]+", " ").trim();
        if (stripped.length() > 96) return stripped.substring(0, 96) + "…";
        return stripped;
    }

    /** The first two stack frames inside this module, or empty when the throwable has none. */
    private static String firstOwnFrame(Throwable error) {
        StackTraceElement[] trace = error.getStackTrace();
        if (trace == null) return "";
        StringBuilder out = new StringBuilder();
        for (StackTraceElement frame : trace) {
            String cls = frame.getClassName();
            if (!cls.startsWith("com.spotifyplusplus")) continue;
            if (out.length() > 0) out.append(" <- ");
            out.append(cls.substring(cls.lastIndexOf('.') + 1)).append(':').append(frame.getLineNumber());
            if (out.indexOf("<-") > 0) break;
        }
        return out.toString();
    }
}
