package com.spotifyplusplus.auto;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;
import com.spotifyplusplus.xposed.XpLog;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * Version-keyed on-disk symbol cache for {@link AndroidAutoResolver}.
 *
 * <p>Only complete, validated discoveries are persisted. On warm starts, symbols re-hydrate via
 * exact reflection signatures without loading DexKit, eliminating the startup race against the
 * host's first dashboard composition. Any version mismatch, missing class, or signature drift
 * discards the file and falls back to fresh DexKit discovery.
 *
 * <p>This port keeps the upstream record format and integrity rules, limited to the symbol set this
 * fork's {@link AndroidAutoResolver.Results} exposes: weather view model, dashboard cards, compact
 * media slot, composition-recovery tables and the full-player owners.
 */
final class AutoSymbolCache {
    // Bump when AndroidAutoResolver matchers or persisted field semantics change.
    static final int RESOLVER_REVISION = 1;
    private static final String SCHEMA_VERSION = "1";
    private static final String FILE_NAME = "spicy-auto-symbols.properties";
    private static final long MAX_CACHE_BYTES = 256 * 1024;
    private static final String[] CORE_UNRESOLVED_KEYS = {
            "resolverUnresolved",
            "weatherUnresolved",
            "dashboardCardsUnresolved",
            "mediaUnresolved",
            "interopUnresolved",
            "compositionRecoveryUnresolved",
            "weatherGeometryUnresolved",
            "fullTemplateUnresolved",
            "playerSpaceUnresolved",
            "mediaBadgesUnresolved",
            "expandedMediaUnresolved"
    };

    private AutoSymbolCache() {}

    static File cacheFile(Context context) {
        if (context == null) return null;
        try {
            File dir = context.getNoBackupFilesDir();
            return dir == null ? null : new File(dir, FILE_NAME);
        } catch (Throwable error) {
            XpLog.log("[SpicyAuto] symbol cache storage unavailable: " + error.getClass().getSimpleName());
            return null;
        }
    }

    static String identity(Context context, int temperatureId, int explicitId) {
        ApplicationInfo app = context == null ? null : context.getApplicationInfo();
        String sourceDir = app == null ? "" : app.sourceDir;
        StringBuilder id = new StringBuilder("resolver=").append(RESOLVER_REVISION);
        if (context != null) {
            try {
                PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
                long versionCode = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
                id.append('|').append(context.getPackageName())
                        .append('|').append(versionCode)
                        .append('|').append(info.lastUpdateTime);
            } catch (Throwable ignored) {
                id.append('|').append(context.getPackageName());
            }
        }
        appendApk(id, sourceDir);
        if (app != null && app.splitSourceDirs != null) {
            String[] splits = app.splitSourceDirs.clone();
            Arrays.sort(splits);
            for (String path : splits) appendApk(id, path);
        }
        id.append("|temp=").append(temperatureId).append("|explicit=").append(explicitId);
        return id.toString();
    }

    static String apkIdentity(String apk, int temperatureId, int explicitId) {
        StringBuilder id = new StringBuilder("resolver=").append(RESOLVER_REVISION);
        appendApk(id, apk);
        id.append("|temp=").append(temperatureId).append("|explicit=").append(explicitId);
        return id.toString();
    }

    private static void appendApk(StringBuilder id, String path) {
        if (path == null || path.isEmpty()) return;
        File file = new File(path);
        id.append('|').append(path).append(':').append(file.length()).append(':').append(file.lastModified());
    }

    static boolean isCacheable(AndroidAutoResolver.Results r) {
        if (r == null) return false;
        for (String key : CORE_UNRESOLVED_KEYS) {
            if (r.diagnostics.containsKey(key)) return false;
        }
        if (r.weatherRenderer == null || r.weatherCallers == null
                || r.weatherViewModel == null || r.weatherViewModelConstructor == null
                || r.dashboardDispatcher == null || r.dashboardLayout == null || r.dashboardCardsRead == null
                || r.navigationSuggestionCardField == null || r.navigationSuggestionCard == null
                || r.mediaComposeEntry == null || r.mediaModelDump == null || r.mediaObservableRead == null
                || r.mediaModelGetters == null || r.mediaModelGetters.length == 0
                || r.mediaArtwork == null || r.mediaArtworkContent == null || r.mediaArtworkModifier == null
                || r.mediaContentSlot == null || r.mediaTextContainer == null
                || r.mediaTextAlignmentField == null || r.mediaTextAlignment == null
                || r.mediaPaddingConstructor == null || r.zeroMediaPadding == null
                || r.fillContentModifier == null || r.columnWeightModifier == null
                || r.mediaWrapHeightModifier == null || r.currentScope == null
                || r.invalidateScope == null || r.markScopeUsed == null
                || r.androidViewEmitter == null || r.androidViewNoOpField == null || r.androidViewNoOp == null
                || r.emptyModifierField == null || r.emptyModifier == null
                || r.compositionSlots == null || r.compositionTables == null || r.compositionTables.length == 0
                || r.fullMediaDispatcher == null || r.fullMediaContent == null || r.fullMediaContent.length == 0
                || r.fullMediaArtwork == null || r.fullMediaArtwork.length == 0) {
            return false;
        }
        // The compact slot contract this fork hooks is the 21-parameter Gearhead layout. A different
        // arity means the argument indices the installed hooks use no longer match, so nothing about
        // this discovery is safe to replay from disk.
        if (r.mediaContentSlot.getParameterCount() != 21) return false;
        if (r.graphicsLayer != null) {
            int layerParams = r.graphicsLayer.getParameterCount();
            if (layerParams != 9 && layerParams != 10) return false;
        }
        // Dependent optional groups must be complete so partial cache records never disable a stage.
        if (!allOrNone(r.graphicsLayer, r.floatStateConstructor, r.floatStateRead, r.floatStateWrite)) return false;
        if (!allOrNone(r.weatherSizeModifier, r.weatherSizeValue, r.weatherObserverCallback, r.weatherModifierAll)) {
            return false;
        }
        if (!allOrNone(r.fullMediaProgress, r.mediaThumbnail)) return false;
        if (!allOrNone(r.mediaBadgeContent, r.mediaBadgeListRead, r.mediaBadgeTextScope)) return false;
        if (!allOrNone(r.fullBadgePainter, r.fullBadgeDrawable, r.fullBadgeIcon,
                r.carIconRead, r.iconResourceId, r.iconResourcePackage)) {
            return false;
        }
        if (!allOrNone(r.metadataApply, r.mediaPlaybackUpdate, r.mediaIdentityWriter, r.mediaIdentity)) return false;
        return true;
    }

    private static boolean allOrNone(Object... values) {
        boolean any = false;
        boolean all = true;
        for (Object value : values) {
            if (value != null) any = true;
            else all = false;
        }
        return !any || all;
    }

    static boolean save(File file, String identity, AndroidAutoResolver.Results r) {
        if (file == null || identity == null || identity.isEmpty() || !isCacheable(r)) return false;
        Properties props = new Properties();
        props.setProperty("identity", identity);
        props.setProperty("schemaVersion", SCHEMA_VERSION);

        putMethod(props, "weatherRenderer", r.weatherRenderer);
        putMethod(props, "legacyWeatherRenderer", r.legacyWeatherRenderer);
        putMethods(props, "weatherCallers", r.weatherCallers);
        putConstructor(props, "weatherViewModelConstructor", r.weatherViewModelConstructor);
        putClass(props, "weatherViewModel", r.weatherViewModel);

        putMethod(props, "dashboardDispatcher", r.dashboardDispatcher);
        putMethod(props, "dashboardLayout", r.dashboardLayout);
        putMethod(props, "dashboardCardsRead", r.dashboardCardsRead);
        putField(props, "navigationSuggestionCardField", r.navigationSuggestionCardField);

        putMethod(props, "mediaComposeEntry", r.mediaComposeEntry);
        putMethod(props, "mediaArtwork", r.mediaArtwork);
        putMethod(props, "mediaArtworkContent", r.mediaArtworkContent);
        putMethod(props, "mediaArtworkModifier", r.mediaArtworkModifier);
        putMethod(props, "graphicsLayer", r.graphicsLayer);
        putConstructor(props, "floatStateConstructor", r.floatStateConstructor);
        putMethod(props, "floatStateRead", r.floatStateRead);
        putMethod(props, "floatStateWrite", r.floatStateWrite);
        putMethod(props, "mediaContentSlot", r.mediaContentSlot);
        putMethod(props, "mediaTextContainer", r.mediaTextContainer);
        putField(props, "mediaTextAlignmentField", r.mediaTextAlignmentField);
        putConstructor(props, "mediaPaddingConstructor", r.mediaPaddingConstructor);
        putMethod(props, "fillContentModifier", r.fillContentModifier);
        putMethod(props, "columnWeightModifier", r.columnWeightModifier);
        putMethod(props, "mediaWrapHeightModifier", r.mediaWrapHeightModifier);
        putMethod(props, "currentScope", r.currentScope);
        putMethod(props, "invalidateScope", r.invalidateScope);
        putMethod(props, "markScopeUsed", r.markScopeUsed);

        putFields(props, "compositionTables", r.compositionTables);
        putField(props, "compositionSlots", r.compositionSlots);

        putMethod(props, "androidViewEmitter", r.androidViewEmitter);
        putField(props, "androidViewNoOpField", r.androidViewNoOpField);
        putField(props, "emptyModifierField", r.emptyModifierField);

        putMethod(props, "weatherSizeModifier", r.weatherSizeModifier);
        putField(props, "weatherSizeValue", r.weatherSizeValue);
        putField(props, "weatherObserverCallback", r.weatherObserverCallback);
        putMethod(props, "weatherModifierAll", r.weatherModifierAll);

        putMethod(props, "mediaModelDump", r.mediaModelDump);
        putMethod(props, "mediaObservableRead", r.mediaObservableRead);
        putMethods(props, "mediaModelGetters", r.mediaModelGetters);

        putMethod(props, "metadataApply", r.metadataApply);
        putMethod(props, "mediaPlaybackUpdate", r.mediaPlaybackUpdate);
        putMethod(props, "mediaIdentityWriter", r.mediaIdentityWriter);
        putField(props, "mediaIdentity", r.mediaIdentity);

        putMethod(props, "fullMediaDispatcher", r.fullMediaDispatcher);
        putMethods(props, "fullMediaContent", r.fullMediaContent);
        putMethods(props, "fullMediaArtwork", r.fullMediaArtwork);
        putMethod(props, "fullMediaProgress", r.fullMediaProgress);
        putMethod(props, "mediaThumbnail", r.mediaThumbnail);

        putMethod(props, "mediaBadgeContent", r.mediaBadgeContent);
        putMethod(props, "mediaBadgeListRead", r.mediaBadgeListRead);
        putClass(props, "mediaBadgeTextScope", r.mediaBadgeTextScope);

        putMethod(props, "fullBadgePainter", r.fullBadgePainter);
        putMethod(props, "fullBadgeDrawable", r.fullBadgeDrawable);
        putMethod(props, "carIconRead", r.carIconRead);
        putMethod(props, "iconResourceId", r.iconResourceId);
        putMethod(props, "iconResourcePackage", r.iconResourcePackage);
        putField(props, "fullBadgeIcon", r.fullBadgeIcon);

        File temporary = null;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
            temporary = File.createTempFile("auto-symbols-", ".tmp", parent);
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                props.store(out, null);
            }
            Files.move(temporary.toPath(), file.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException | SecurityException ignored) {
            return false;
        } finally {
            if (temporary != null && temporary.exists()) temporary.delete();
        }
    }

    static AndroidAutoResolver.Results load(File file, String identity, ClassLoader loader) {
        if (file == null || identity == null || identity.isEmpty() || loader == null
                || !file.isFile() || file.length() == 0 || file.length() > MAX_CACHE_BYTES) {
            return null;
        }
        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(file)) {
            props.load(in);
        } catch (IOException | IllegalArgumentException | SecurityException ignored) {
            file.delete();
            return null;
        }
        if (!identity.equals(props.getProperty("identity"))
                || !SCHEMA_VERSION.equals(props.getProperty("schemaVersion"))) {
            return null;
        }
        try {
            AndroidAutoResolver.Results r = new AndroidAutoResolver.Results();
            r.fromCache = true;

            r.weatherRenderer = readMethod(props, "weatherRenderer", loader, true);
            r.legacyWeatherRenderer = readMethod(props, "legacyWeatherRenderer", loader, false);
            r.weatherCallers = readMethods(props, "weatherCallers", loader);
            r.weatherViewModelConstructor = readConstructor(props, "weatherViewModelConstructor", loader, true);
            r.weatherViewModel = readClass(props, "weatherViewModel", loader, true);
            Field[] modelFields = r.weatherViewModel.getDeclaredFields();
            for (Field field : modelFields) field.setAccessible(true);
            r.weatherCandidateFields = modelFields;

            r.dashboardDispatcher = readMethod(props, "dashboardDispatcher", loader, true);
            r.dashboardLayout = readMethod(props, "dashboardLayout", loader, true);
            r.dashboardCardsRead = readMethod(props, "dashboardCardsRead", loader, true);
            r.navigationSuggestionCardField = readField(props, "navigationSuggestionCardField", loader, true);
            if (!Modifier.isStatic(r.navigationSuggestionCardField.getModifiers())
                    || !Modifier.isFinal(r.navigationSuggestionCardField.getModifiers())) {
                throw new IllegalStateException("Cached navigation card is not static final");
            }
            r.navigationSuggestionCard = requireNonNull(r.navigationSuggestionCardField.get(null), "navigationSuggestionCard");

            r.mediaComposeEntry = readMethod(props, "mediaComposeEntry", loader, true);
            r.mediaArtwork = readMethod(props, "mediaArtwork", loader, true);
            r.mediaArtworkContent = readMethod(props, "mediaArtworkContent", loader, false);
            r.mediaArtworkModifier = readMethod(props, "mediaArtworkModifier", loader, false);
            r.graphicsLayer = readMethod(props, "graphicsLayer", loader, false);
            r.floatStateConstructor = readConstructor(props, "floatStateConstructor", loader, false);
            r.floatStateRead = readMethod(props, "floatStateRead", loader, false);
            r.floatStateWrite = readMethod(props, "floatStateWrite", loader, false);
            r.mediaContentSlot = readMethod(props, "mediaContentSlot", loader, true);
            r.mediaTextContainer = readMethod(props, "mediaTextContainer", loader, true);
            r.mediaTextAlignmentField = readField(props, "mediaTextAlignmentField", loader, true);
            r.mediaTextAlignment = readStaticValue(r.mediaTextAlignmentField, "mediaTextAlignment");
            r.mediaPaddingConstructor = readConstructor(props, "mediaPaddingConstructor", loader, true);
            r.zeroMediaPadding = requireNonNull(
                    r.mediaPaddingConstructor.newInstance(0f, 0f, 0f, 0f), "zeroMediaPadding");
            r.fillContentModifier = readMethod(props, "fillContentModifier", loader, true);
            r.columnWeightModifier = readMethod(props, "columnWeightModifier", loader, true);
            r.mediaWrapHeightModifier = readMethod(props, "mediaWrapHeightModifier", loader, true);
            r.currentScope = readMethod(props, "currentScope", loader, true);
            r.invalidateScope = readMethod(props, "invalidateScope", loader, true);
            r.markScopeUsed = readMethod(props, "markScopeUsed", loader, true);

            r.compositionTables = readFields(props, "compositionTables", loader);
            r.compositionSlots = readField(props, "compositionSlots", loader, false);

            r.androidViewEmitter = readMethod(props, "androidViewEmitter", loader, true);
            r.androidViewNoOpField = readField(props, "androidViewNoOpField", loader, true);
            r.androidViewNoOp = readStaticValue(r.androidViewNoOpField, "androidViewNoOp");
            r.emptyModifierField = readField(props, "emptyModifierField", loader, true);
            r.emptyModifier = readStaticValue(r.emptyModifierField, "emptyModifier");

            r.weatherSizeModifier = readMethod(props, "weatherSizeModifier", loader, false);
            r.weatherSizeValue = readField(props, "weatherSizeValue", loader, false);
            r.weatherObserverCallback = readField(props, "weatherObserverCallback", loader, false);
            r.weatherModifierAll = readMethod(props, "weatherModifierAll", loader, false);

            r.mediaModelDump = readMethod(props, "mediaModelDump", loader, true);
            r.mediaObservableRead = readMethod(props, "mediaObservableRead", loader, true);
            r.mediaModelGetters = readMethods(props, "mediaModelGetters", loader);

            r.metadataApply = readMethod(props, "metadataApply", loader, false);
            r.mediaPlaybackUpdate = readMethod(props, "mediaPlaybackUpdate", loader, false);
            r.mediaIdentityWriter = readMethod(props, "mediaIdentityWriter", loader, false);
            r.mediaIdentity = readField(props, "mediaIdentity", loader, false);

            r.fullMediaDispatcher = readMethod(props, "fullMediaDispatcher", loader, false);
            r.fullMediaContent = readMethods(props, "fullMediaContent", loader);
            r.fullMediaArtwork = readMethods(props, "fullMediaArtwork", loader);
            r.fullMediaProgress = readMethod(props, "fullMediaProgress", loader, false);
            r.mediaThumbnail = readMethod(props, "mediaThumbnail", loader, false);

            r.mediaBadgeContent = readMethod(props, "mediaBadgeContent", loader, false);
            r.mediaBadgeListRead = readMethod(props, "mediaBadgeListRead", loader, false);
            r.mediaBadgeTextScope = readClass(props, "mediaBadgeTextScope", loader, false);

            r.fullBadgePainter = readMethod(props, "fullBadgePainter", loader, false);
            r.fullBadgeDrawable = readMethod(props, "fullBadgeDrawable", loader, false);
            r.carIconRead = readMethod(props, "carIconRead", loader, false);
            r.iconResourceId = readMethod(props, "iconResourceId", loader, false);
            r.iconResourcePackage = readMethod(props, "iconResourcePackage", loader, false);
            r.fullBadgeIcon = readField(props, "fullBadgeIcon", loader, false);

            if (!isCacheable(r)) throw new IllegalStateException("Cached results failed integrity check");
            r.diagnostics.put("symbolCache", "hit");
            r.diagnostics.put("weatherCallerCount", String.valueOf(r.weatherCallers.length));
            r.diagnostics.put("weatherRenderer", r.weatherRenderer.getDeclaringClass().getName() + "." + r.weatherRenderer.getName());
            r.diagnostics.put("dashboardLayout", r.dashboardLayout.getDeclaringClass().getName() + "." + r.dashboardLayout.getName());
            r.diagnostics.put("mediaContentSlot", r.mediaContentSlot.getDeclaringClass().getName() + "." + r.mediaContentSlot.getName());
            return r;
        } catch (Throwable ignored) {
            file.delete();
            return null;
        }
    }

    /**
     * Cold-start preheat. The projection process owns the reusable record, but a stale or
     * half-written file is worse than none: the module service validates the record shape at
     * startup so the first Android Auto composition never pays for a failed replay.
     */
    static boolean warm(Context context) {
        if (context == null) return false;
        try {
            context.getNoBackupFilesDir();
        } catch (Throwable error) {
            XpLog.log("[SpicyAuto] symbol cache preheat storage unavailable");
            return false;
        }
        File file = cacheFile(context);
        if (file == null) return false;
        if (!file.isFile() || file.length() == 0) return false;
        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(file)) {
            props.load(in);
        } catch (IOException | IllegalArgumentException | SecurityException error) {
            file.delete();
            return false;
        }
        String identity = props.getProperty("identity", "");
        if (file.length() > MAX_CACHE_BYTES
                || !SCHEMA_VERSION.equals(props.getProperty("schemaVersion"))
                || !identity.startsWith("resolver=" + RESOLVER_REVISION + "|")) {
            file.delete();
            XpLog.log("[SpicyAuto] symbol cache preheat dropped stale record");
            return false;
        }
        return true;
    }

    private static Object readStaticValue(Field field, String role) throws Exception {
        if (!Modifier.isStatic(field.getModifiers())) {
            throw new IllegalStateException("Cached " + role + " field is not static");
        }
        return requireNonNull(field.get(null), role);
    }

    private static Object requireNonNull(Object value, String role) {
        if (value == null) throw new IllegalStateException("Cached " + role + " is null");
        return value;
    }

    static String methodSignature(Method method) {
        StringBuilder sb = new StringBuilder(method.getDeclaringClass().getName())
                .append('|').append(method.getName())
                .append('|').append(method.getReturnType().getName())
                .append('|').append(method.getModifiers());
        for (Class<?> type : method.getParameterTypes()) sb.append('|').append(type.getName());
        return sb.toString();
    }

    static String constructorSignature(Constructor<?> ctor) {
        StringBuilder sb = new StringBuilder(ctor.getDeclaringClass().getName())
                .append("|<init>|").append(ctor.getModifiers());
        for (Class<?> type : ctor.getParameterTypes()) sb.append('|').append(type.getName());
        return sb.toString();
    }

    static String fieldSignature(Field field) {
        return field.getDeclaringClass().getName()
                + '|' + field.getName()
                + '|' + field.getType().getName()
                + '|' + field.getModifiers();
    }

    private static void putMethod(Properties props, String key, Method method) {
        if (method != null) props.setProperty("m." + key, methodSignature(method));
    }

    private static void putMethods(Properties props, String key, Method[] methods) {
        if (methods == null || methods.length == 0) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < methods.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(methodSignature(methods[i]));
        }
        props.setProperty("ms." + key, sb.toString());
    }

    private static void putConstructor(Properties props, String key, Constructor<?> ctor) {
        if (ctor != null) props.setProperty("c." + key, constructorSignature(ctor));
    }

    private static void putField(Properties props, String key, Field field) {
        if (field != null) props.setProperty("f." + key, fieldSignature(field));
    }

    private static void putFields(Properties props, String key, Field[] fields) {
        if (fields == null || fields.length == 0) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) sb.append('\n');
            sb.append(fieldSignature(fields[i]));
        }
        props.setProperty("fs." + key, sb.toString());
    }

    private static void putClass(Properties props, String key, Class<?> cls) {
        if (cls != null) props.setProperty("k." + key, cls.getName());
    }

    private static Method readMethod(Properties props, String key, ClassLoader loader, boolean required) throws Exception {
        String signature = props.getProperty("m." + key);
        if (signature == null || signature.isEmpty()) {
            if (required) throw new IllegalStateException("Cached " + key + " missing");
            return null;
        }
        return resolveMethod(signature, loader);
    }

    private static Method[] readMethods(Properties props, String key, ClassLoader loader) throws Exception {
        String signature = props.getProperty("ms." + key);
        if (signature == null || signature.isEmpty()) return new Method[0];
        String[] lines = signature.split("\n");
        List<Method> methods = new ArrayList<>(lines.length);
        for (String line : lines) if (!line.isEmpty()) methods.add(resolveMethod(line, loader));
        return methods.toArray(new Method[0]);
    }

    private static Method resolveMethod(String sig, ClassLoader loader) throws Exception {
        String[] parts = sig.split("\\|");
        if (parts.length < 4) throw new IllegalStateException("Malformed method signature");
        Class<?> owner = Class.forName(parts[0], false, loader);
        Class<?>[] params = new Class<?>[parts.length - 4];
        for (int i = 4; i < parts.length; i++) params[i - 4] = type(parts[i], loader);
        Method method = owner.getDeclaredMethod(parts[1], params);
        if (method.getModifiers() != Integer.parseInt(parts[3])
                || !method.getReturnType().getName().equals(parts[2])) {
            throw new IllegalStateException("Cached method drifted " + sig);
        }
        method.setAccessible(true);
        return method;
    }

    private static Constructor<?> readConstructor(Properties props, String key, ClassLoader loader, boolean required)
            throws Exception {
        String signature = props.getProperty("c." + key);
        if (signature == null || signature.isEmpty()) {
            if (required) throw new IllegalStateException("Cached " + key + " missing");
            return null;
        }
        String[] parts = signature.split("\\|");
        if (parts.length < 3) throw new IllegalStateException("Malformed constructor signature");
        Class<?> owner = Class.forName(parts[0], false, loader);
        Class<?>[] params = new Class<?>[parts.length - 3];
        for (int i = 3; i < parts.length; i++) params[i - 3] = type(parts[i], loader);
        Constructor<?> ctor = owner.getDeclaredConstructor(params);
        if (ctor.getModifiers() != Integer.parseInt(parts[2]))
            throw new IllegalStateException("Cached constructor drifted " + signature);
        ctor.setAccessible(true);
        return ctor;
    }

    private static Field readField(Properties props, String key, ClassLoader loader, boolean required) throws Exception {
        String signature = props.getProperty("f." + key);
        if (signature == null || signature.isEmpty()) {
            if (required) throw new IllegalStateException("Cached " + key + " missing");
            return null;
        }
        return resolveField(signature, loader);
    }

    private static Field[] readFields(Properties props, String key, ClassLoader loader) throws Exception {
        String signature = props.getProperty("fs." + key);
        if (signature == null || signature.isEmpty()) return new Field[0];
        String[] lines = signature.split("\n");
        List<Field> fields = new ArrayList<>(lines.length);
        for (String line : lines) if (!line.isEmpty()) fields.add(resolveField(line, loader));
        return fields.toArray(new Field[0]);
    }

    private static Field resolveField(String signature, ClassLoader loader) throws Exception {
        String[] parts = signature.split("\\|");
        if (parts.length != 4) throw new IllegalStateException("Malformed field signature");
        Class<?> owner = Class.forName(parts[0], false, loader);
        Field field = owner.getDeclaredField(parts[1]);
        if (!field.getType().getName().equals(parts[2])
                || field.getModifiers() != Integer.parseInt(parts[3])) {
            throw new IllegalStateException("Cached field drifted " + signature);
        }
        field.setAccessible(true);
        return field;
    }

    private static Class<?> readClass(Properties props, String key, ClassLoader loader, boolean required)
            throws Exception {
        String name = props.getProperty("k." + key);
        if (name == null || name.isEmpty()) {
            if (required) throw new IllegalStateException("Cached " + key + " missing");
            return null;
        }
        return Class.forName(name, false, loader);
    }

    private static Class<?> type(String name, ClassLoader loader) throws ClassNotFoundException {
        switch (name) {
            case "boolean": return boolean.class;
            case "byte": return byte.class;
            case "char": return char.class;
            case "short": return short.class;
            case "int": return int.class;
            case "long": return long.class;
            case "float": return float.class;
            case "double": return double.class;
            case "void": return void.class;
            default: return Class.forName(name, false, loader);
        }
    }
}
