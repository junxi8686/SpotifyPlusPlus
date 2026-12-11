package com.spotifyplusplus.auto;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;

/** Explicit Binder transport for hosts that cannot query the module's provider. */
public final class AutoPrototypeService extends Service {
    private final IAutoPrototype.Stub binder = new IAutoPrototype.Stub() {
        @Override public Bundle call(String method, Bundle extras) {
            return AutoPrototypeProvider.instance.call(method, null, extras);
        }
    };

    @Override public void onCreate() {
        super.onCreate();
        // AA bridge visibility and the version-keyed symbol record are warmed here so the first
        // projected composition never races package-update visibility or a half-written cache.
        AutoBridgeAccess.grant(this);
        AutoSymbolCache.warm(this);
    }

    @Override public IBinder onBind(Intent intent) { return binder; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        AutoBridgeAccess.grantUriPermissions(this);
        return START_NOT_STICKY;
    }
}
