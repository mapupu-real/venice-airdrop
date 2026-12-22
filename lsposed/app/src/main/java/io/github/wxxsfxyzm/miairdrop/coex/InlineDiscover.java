package io.github.wxxsfxyzm.miairdrop.coex;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * AirDrop discovery embedded in the system share panel (5.5.2):
 *
 * com.android.intentresolver calls
 * IMiShareService.discoverWithIntent(callback, Intent{UI_MISHARE_SUPPORT_APPLE_STYLE=true,
 * UI_MISHARE_AIRDROP_ONLY=false}) to fill the share sheet device row. The stock service only
 * runs Xiaomi discovery for that call. When that happens, this hook sends
 * com.miui.mishare.action.AIRDROP_FORCE_START_DISCOVER to MiShareService, which acquires
 * AirDrop discover authorization and starts AWDL discovery, so Apple peers discovered by
 * AirDropShareBridge are broadcast through DeviceListManager to the share sheet callback.
 *
 * Lifecycle: the matching stopDiscover(IMiShareDiscoverCallback) call (or binder death, or a
 * 120 s safety timeout refreshed by every new discoverWithIntent call) sends
 * AIRDROP_FORCE_STOP_DISCOVER when the last inline-started callback is gone.
 * airDropOnly=true calls (the stock AirDrop search dialog) never start an extra inline
 * discovery. Receiving (mishare_switch_status=2) is a separate authorization and is never
 * stopped here: FORCE_STOP_DISCOVER only releases the discover authorization.
 */
final class InlineDiscover {
    private static final String MISHARE_SERVICE = "com.miui.mishare.connectivity.MiShareService";
    private static final String STUB_CLASS = "com.miui.mishare.connectivity.MiShareService$b";
    private static final String DISCOVER_CALLBACK = "com.miui.mishare.IMiShareDiscoverCallback";
    private static final String REMOTE_DEVICE = "com.miui.mishare.RemoteDevice";

    private static final String FORCE_START = "com.miui.mishare.action.AIRDROP_FORCE_START_DISCOVER";
    private static final String FORCE_STOP = "com.miui.mishare.action.AIRDROP_FORCE_STOP_DISCOVER";
    private static final String EXTRA_APPLE_STYLE = "UI_MISHARE_SUPPORT_APPLE_STYLE";
    private static final String EXTRA_AIRDROP_ONLY = "UI_MISHARE_AIRDROP_ONLY";
    private static final String EXTRA_PACKAGE_NAME = "android.intent.extra.PACKAGE_NAME";
    private static final String KEY_CONNECTION_AIRDROP = "connection_airdrop";
    private static final String KEY_NICKNAME = "nickname";
    private static final String KEY_DEVICE_TYPE = "key_device_type";
    private static final String SWITCH = "mishare_switch_status";
    private static final int SWITCH_EVERYONE = 2;
    private static final long SAFE_TIMEOUT_MS = 120_000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    // Main thread writes; DeviceListManager may read from binder threads, hence concurrent.
    private final Map<IBinder, Client> clients = new ConcurrentHashMap<>();
    private final Set<IBinder> allowLogged = ConcurrentHashMap.newKeySet();
    private volatile Context serviceContext;
    private Field outerField;

    private final Runnable timeout = new Runnable() {
        @Override
        public void run() {
            if (clients.isEmpty()) return;
            int refs = clients.size();
            for (Client client : clients.values()) {
                try {
                    client.binder.unlinkToDeath(client.death, 0);
                } catch (Throwable ignored) {
                }
            }
            clients.clear();
            Log.w(CoexModule.TAG, "inline discover safety timeout (" + SAFE_TIMEOUT_MS
                    + "ms) refs=" + refs + ", stopping");
            logReceiving("timeout");
            sendForce(FORCE_STOP, "timeout");
        }
    };

    private final class Client {
        final IBinder binder;
        final IBinder.DeathRecipient death;

        Client(IBinder binder) {
            this.binder = binder;
            this.death = () -> {
                Log.w(CoexModule.TAG, "inline discover callback died cb=#" + System.identityHashCode(binder));
                handler.post(() -> onStop(binder, "binderDied"));
            };
        }
    }

    void install(XposedModule module, ClassLoader loader) throws Exception {
        Class<?> callbackClass = loader.loadClass(DISCOVER_CALLBACK);
        Class<?> stubClass = loader.loadClass(STUB_CLASS);

        Method discover = stubClass.getDeclaredMethod("discoverWithIntent", callbackClass, Intent.class);
        module.hook(discover)
                .setId("inline_discover_call")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        Context context = resolveService(chain.getThisObject());
                        IBinder binder = binderOf(chain.getArg(0));
                        Intent intent = (Intent) chain.getArg(1);
                        if (context != null && binder != null) {
                            handler.post(() -> onDiscover(binder, intent));
                        } else {
                            Log.w(CoexModule.TAG, "inline discover skipped (contextOrBinderMissing)");
                        }
                    } catch (Throwable error) {
                        Log.e(CoexModule.TAG, "inline discover call hook error", error);
                    }
                    return result;
                });

        Method stop = stubClass.getDeclaredMethod("stopDiscover", callbackClass);
        module.hook(stop)
                .setId("inline_discover_stop")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        IBinder binder = binderOf(chain.getArg(0));
                        if (binder != null) handler.post(() -> onStop(binder, "stopDiscover"));
                    } catch (Throwable error) {
                        Log.e(CoexModule.TAG, "inline discover stop hook error", error);
                    }
                    return result;
                });

        // Every discovered device (Xiaomi or Apple) goes through MiShareService.j(RemoteDevice)
        // into DeviceListManager. Log only Apple peers, with identifiers masked.
        Class<?> remoteClass = loader.loadClass(REMOTE_DEVICE);
        Class<?> miShareClass = loader.loadClass(MISHARE_SERVICE);
        Method notify = miShareClass.getDeclaredMethod("j", remoteClass);
        module.hook(notify)
                .setId("inline_peer_broadcast")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    try {
                        logPeer(chain.getArg(0));
                    } catch (Throwable error) {
                        Log.e(CoexModule.TAG, "inline peer log hook error", error);
                    }
                    return chain.proceed();
                });

        Log.i(CoexModule.TAG, "installed inline discover hooks=" + discover + ", " + stop
                + ", " + notify);

        // Stock DeviceListManager.r(RemoteDevice, callback) only hands AirDrop peers to callbacks
        // whose discovery bundle has UI_MISHARE_AIRDROP_ONLY=true. The share panel callback is
        // registered with UI_MISHARE_AIRDROP_ONLY=false (appleStyle=true), so AirDrop peers are
        // silently dropped there. Treat our inline-registered callback as AirDrop-capable.
        try {
            Method allowApple = resolveAllowAppleMethod(loader, callbackClass);
            if (allowApple != null) {
                module.hook(allowApple)
                        .setId("inline_allow_apple_peers")
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .intercept(chain -> {
                            try {
                                IBinder binder = binderOf(chain.getArg(0));
                                if (binder != null && clients.containsKey(binder)) {
                                    if (allowLogged.add(binder)) {
                                        Log.i(CoexModule.TAG, "inline allow Apple peers for callback cb=#"
                                                + System.identityHashCode(binder));
                                    }
                                    return Boolean.TRUE;
                                }
                            } catch (Throwable error) {
                                Log.e(CoexModule.TAG, "inline allow apple hook error", error);
                            }
                            return chain.proceed();
                        });
                Log.i(CoexModule.TAG, "installed inline allow-apple hook=" + allowApple);
            } else {
                Log.w(CoexModule.TAG, "DeviceListManager allow-apple method not found; Apple peers stay filtered");
            }
        } catch (Throwable error) {
            Log.e(CoexModule.TAG, "inline allow apple install failed", error);
        }
    }

    private static Method resolveAllowAppleMethod(ClassLoader loader, Class<?> callbackClass) {
        try {
            // 5.5.2: DeviceListManager is t1.b, predicate l(IMiShareDiscoverCallback)Z
            // (sibling s(IMiShareDiscoverCallback, Bundle)Z is registerDiscoverCallback).
            Class<?> deviceListManager = loader.loadClass("t1.b");
            Method predicate = deviceListManager.getDeclaredMethod("l", callbackClass);
            Method register = deviceListManager.getDeclaredMethod("s", callbackClass, Bundle.class);
            if (predicate.getReturnType() == boolean.class && register.getReturnType() == boolean.class) {
                return predicate;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private void onDiscover(IBinder binder, Intent intent) {
        boolean appleStyle = intent != null && intent.getBooleanExtra(EXTRA_APPLE_STYLE, false);
        boolean airDropOnly = intent != null && intent.getBooleanExtra(EXTRA_AIRDROP_ONLY, false);
        String pkg = intent != null ? intent.getStringExtra(EXTRA_PACKAGE_NAME) : null;
        Log.i(CoexModule.TAG, "discoverWithIntent appleStyle=" + appleStyle + " airDropOnly="
                + airDropOnly + " package=" + pkg + " cb=#" + System.identityHashCode(binder));

        if (appleStyle && !airDropOnly) {
            if (clients.containsKey(binder)) {
                Log.i(CoexModule.TAG, "inline discover refreshed refs=" + clients.size());
            } else {
                Client client = new Client(binder);
                try {
                    binder.linkToDeath(client.death, 0);
                } catch (Throwable error) {
                    Log.w(CoexModule.TAG, "inline discover linkToDeath failed: " + error);
                }
                clients.put(binder, client);
                if (clients.size() == 1) {
                    logReceiving("start");
                    sendForce(FORCE_START, "share panel opened");
                } else {
                    Log.i(CoexModule.TAG, "inline discover already active refs=" + clients.size());
                }
            }
            scheduleTimeout();
            return;
        }
        if (airDropOnly) {
            Log.i(CoexModule.TAG, "skip inline start (airDropOnly=true, stock AirDrop page owns discovery)");
        }
        // Any new discoverWithIntent call refreshes the safety timer of an active inline discovery.
        if (!clients.isEmpty()) scheduleTimeout();
    }

    private void onStop(IBinder binder, String reason) {
        Client client = clients.remove(binder);
        if (client == null) return;
        try {
            binder.unlinkToDeath(client.death, 0);
        } catch (Throwable ignored) {
        }
        Log.i(CoexModule.TAG, "inline discover stop signal reason=" + reason
                + " refs=" + clients.size());
        if (clients.isEmpty()) {
            handler.removeCallbacks(timeout);
            logReceiving("stop");
            sendForce(FORCE_STOP, reason);
        }
    }

    private void scheduleTimeout() {
        handler.removeCallbacks(timeout);
        handler.postDelayed(timeout, SAFE_TIMEOUT_MS);
    }

    private void sendForce(String action, String why) {
        Context context = serviceContext;
        if (context == null) {
            Log.w(CoexModule.TAG, "send " + action + " skipped: no context");
            return;
        }
        try {
            Intent intent = new Intent();
            intent.setClassName(context.getPackageName(), MISHARE_SERVICE);
            intent.setAction(action);
            context.startService(intent);
            Log.i(CoexModule.TAG, "sent " + action + " (" + why + ")");
        } catch (Throwable error) {
            Log.e(CoexModule.TAG, "send " + action + " failed", error);
        }
    }

    private void logReceiving(String phase) {
        Context context = serviceContext;
        if (context == null) return;
        try {
            int state = Settings.System.getInt(context.getContentResolver(), SWITCH, 0);
            Log.i(CoexModule.TAG, "inline discover " + phase + ": mishare_switch_status=" + state
                    + (state == SWITCH_EVERYONE ? " (receiving on, receive stays untouched)" : ""));
        } catch (Throwable error) {
            Log.w(CoexModule.TAG, "read " + SWITCH + " failed: " + error);
        }
    }

    private void logPeer(Object remote) throws Exception {
        if (remote == null) return;
        Class<?> type = remote.getClass();
        Bundle extras = (Bundle) type.getMethod("getExtras").invoke(remote);
        if (extras == null || !extras.getBoolean(KEY_CONNECTION_AIRDROP, false)) return;
        String id = (String) type.getMethod("getDeviceId").invoke(remote);
        String nickname = extras.getString(KEY_NICKNAME);
        int deviceType = extras.getInt(KEY_DEVICE_TYPE, 0);
        Log.i(CoexModule.TAG, "Apple peer broadcast: nickname=" + nickname + " deviceId="
                + maskId(id) + " type=" + deviceType);
    }

    private static String maskId(String value) {
        if (value == null) return "null";
        int hash = value.indexOf('#');
        if (hash > 0 && hash <= 6) return value.substring(0, hash + 1) + "***(" + value.length() + ")";
        return value.length() <= 4 ? "***" : value.substring(0, 2) + "***(" + value.length() + ")";
    }

    private static IBinder binderOf(Object callback) throws Exception {
        if (callback == null) return null;
        if (callback instanceof IBinder) return (IBinder) callback;
        Object binder = callback.getClass().getMethod("asBinder").invoke(callback);
        return binder instanceof IBinder ? (IBinder) binder : null;
    }

    private Context resolveService(Object stub) {
        Context cached = serviceContext;
        if (cached != null) return cached;
        try {
            if (outerField == null) {
                for (Field field : stub.getClass().getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())
                            && field.getType().getName().equals(MISHARE_SERVICE)) {
                        field.setAccessible(true);
                        outerField = field;
                        break;
                    }
                }
            }
            Object outer = outerField != null ? outerField.get(stub) : null;
            if (outer instanceof Context) {
                serviceContext = (Context) outer;
                return serviceContext;
            }
        } catch (Throwable error) {
            Log.e(CoexModule.TAG, "resolve MiShareService failed", error);
        }
        return null;
    }
}
