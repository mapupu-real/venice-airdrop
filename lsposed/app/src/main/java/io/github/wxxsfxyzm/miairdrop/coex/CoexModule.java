package io.github.wxxsfxyzm.miairdrop.coex;

import android.util.Log;

import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * AirDrop 接收绑定: Xiaomi Share AirDrop receiving follows Xiaomi Share's own
 * visibility switch ("everyone", 10 minutes, in Settings or the Control Center
 * tile), not the receive page.
 *
 * Installed in Xiaomi Share's main process where MiShareService and AirDropService run:
 *   - {@link ReceiveWindow}: AirDrop receiving follows Xiaomi Share's own visibility switch
 *     ("everyone", 10 minutes), not the receive page;
 *   - {@link InlineDiscover}: when the system share panel asks for Apple-style discovery
 *     (discoverWithIntent appleStyle=true, airDropOnly=false), start AirDrop discover
 *     headlessly and stop it when the panel goes away.
 * No Wi-Fi coexistence hook and no receive page text hook are installed.
 */
public final class CoexModule extends XposedModule {
    static final String TAG = "MiAirDropCoex";
    private static final String PACKAGE = "com.miui.mishare.connectivity";

    private final AtomicBoolean installed = new AtomicBoolean();
    private String processName;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!PACKAGE.equals(param.getPackageName()) || !param.isFirstPackage()
                || !installed.compareAndSet(false, true))
            return;
        // MiShareService and AirDropService run in the main process.
        if (!PACKAGE.equals(processName)) return;
        try {
            new ReceiveWindow().install(this, param.getApplicationInfo().sourceDir,
                    param.getClassLoader());
        } catch (Throwable error) {
            Log.e(TAG, "receive window install failed", error);
        }
        try {
            new InlineDiscover().install(this, param.getClassLoader());
        } catch (Throwable error) {
            Log.e(TAG, "inline discover install failed", error);
        }
        try {
            new WifiReceiverFix(this).install(this, param.getClassLoader());
        } catch (Throwable error) {
            Log.e(TAG, "wifi receiver fix install failed", error);
        }
    }
}
