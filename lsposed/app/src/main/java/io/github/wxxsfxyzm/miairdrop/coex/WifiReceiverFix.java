package io.github.wxxsfxyzm.miairdrop.coex;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * Makes Xiaomi Share 5.5.2's AWDL handoff independent of the delayed Wi-Fi
 * STATE_CHANGE broadcast.
 *
 * WifiConflictManager.g() calls WifiManager.disconnect() and waits up to 2000 ms for the
 * broadcast to set its monitor. While the share panel (com.android.intentresolver) is in
 * front, the mishare process is in the background and the system can delay that broadcast
 * past the wait (Wi-Fi auto-reconnects in the meantime), so g() times out and AwdlManager
 * fails closed with "XOS not available".
 *
 * Two cooperative fixes:
 * 1. The conflict manager's receiver is moved off the main looper onto a private
 *    background Handler (also avoids the AwdlManager monitor contention with the main
 *    thread).
 * 2. While WifiConflictManager.g() is waiting, a polling thread watches
 *    WifiManager.getConnectionInfo() for the supplicant actually leaving CONNECTED and,
 *    if the broadcast has not arrived, feeds the conflict manager the same STATE_CHANGE
 *    intent with DetailedState.DISCONNECTED through its own receiver. The original g()
 *    then wakes up on its monitor exactly as if the broadcast had arrived in time.
 */
final class WifiReceiverFix {
    private static final String ACTION_STATE = "android.net.wifi.STATE_CHANGE";
    private static final String ACTION_WIFI_STATE = "android.net.wifi.WIFI_STATE_CHANGED";

    private HandlerThread thread;
    private final Set<BroadcastReceiver> moved =
            Collections.newSetFromMap(new IdentityHashMap<>());
    private boolean observerHooked;
    private boolean conflictHooked;

    private final XposedModule module;
    private volatile Context appContext;
    private volatile BroadcastReceiver monitorReceiver;

    WifiReceiverFix(XposedModule module) {
        this.module = module;
    }

    void install(XposedModule module, ClassLoader appLoader) throws Exception {
        Class<?> awdl = appLoader.loadClass("com.xiaomi.sharop.awdl.AwdlManager");
        Method register = awdl.getDeclaredMethod("b", Context.class);
        module.hook(register)
                .setId("wifi_monitor_receiver_off_main")
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    Object result = chain.proceed();
                    try {
                        moveReceiver(chain.getArg(0), chain.getThisObject());
                    } catch (Throwable error) {
                        Log.e(CoexModule.TAG, "wifi monitor receiver move failed", error);
                    }
                    return result;
                });
        Log.i(CoexModule.TAG, "installed wifi receiver off-main hook=" + register);
    }

    private void moveReceiver(Object contextArg, Object awdl) throws Exception {
        if (!(contextArg instanceof Context)) return;
        Context context = (Context) contextArg;
        Object holder = findHolder(awdl);
        if (holder == null) return;
        BroadcastReceiver receiver = findReceiver(holder);
        if (receiver == null) return;
        appContext = context.getApplicationContext();
        monitorReceiver = receiver;
        hookObserver(receiver);
        hookConflict(holder.getClass());
        if (moved.contains(receiver)) return;
        try {
            context.unregisterReceiver(receiver);
        } catch (Throwable ignored) {
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_STATE);
        filter.addAction(ACTION_WIFI_STATE);
        context.registerReceiver(receiver, filter, (String) null, handler());
        moved.add(receiver);
        Log.i(CoexModule.TAG, "wifi monitor receiver moved to background thread");
    }

    private void hookConflict(Class<?> holderClass) {
        if (conflictHooked) return;
        conflictHooked = true;
        try {
            Method waitMethod = null;
            for (Method method : holderClass.getDeclaredMethods()) {
                if (method.getReturnType() == boolean.class && method.getParameterCount() == 0) {
                    waitMethod = method;
                    break;
                }
            }
            if (waitMethod == null) {
                Log.w(CoexModule.TAG, "conflict wait method not found in " + holderClass);
                return;
            }
            module.hook(waitMethod)
                    .setId("wifi_conflict_poll_assist")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        AtomicBoolean done = new AtomicBoolean(false);
                        Thread poller = startPoller(done);
                        try {
                            return chain.proceed();
                        } finally {
                            done.set(true);
                            if (poller != null) poller.interrupt();
                        }
                    });
            Log.i(CoexModule.TAG, "installed conflict poll assist hook=" + waitMethod);
        } catch (Throwable error) {
            Log.e(CoexModule.TAG, "conflict poll assist hook failed", error);
        }
    }

    private Thread startPoller(AtomicBoolean done) {
        final Context context = appContext;
        final BroadcastReceiver receiver = monitorReceiver;
        if (context == null || receiver == null) return null;
        Thread t = new Thread(() -> {
            try {
                WifiManager wm = (WifiManager) context.getSystemService(Context.WIFI_SERVICE);
                if (wm == null) return;
                long deadline = SystemClock.elapsedRealtime() + 1900L;
                String last = null;
                while (!done.get() && SystemClock.elapsedRealtime() < deadline) {
                    WifiInfo info = wm.getConnectionInfo();
                    SupplicantState state = info != null ? info.getSupplicantState() : null;
                    String name = state != null ? state.name() : "null";
                    if (!name.equals(last)) {
                        last = name;
                        Log.i(CoexModule.TAG, "wifi poll supplicant=" + name);
                    }
                    boolean left = state == null
                            || state == SupplicantState.DISCONNECTED
                            || state == SupplicantState.INACTIVE
                            || state == SupplicantState.SCANNING
                            || state == SupplicantState.INTERFACE_DISABLED;
                    if (left) {
                        if (done.get()) return;
                        Log.i(CoexModule.TAG, "wifi poll saw disconnect (supplicant=" + name
                                + "), feeding STATE_CHANGE");
                        Intent synth = new Intent(ACTION_STATE);
                        NetworkInfo ni = new NetworkInfo(ConnectivityManager.TYPE_WIFI,
                                0, "WIFI", "");
                        ni.setDetailedState(NetworkInfo.DetailedState.DISCONNECTED, null, null);
                        synth.putExtra("networkInfo", ni);
                        receiver.onReceive(context, synth);
                        return;
                    }
                    Thread.sleep(20L);
                }
            } catch (InterruptedException ignored) {
            } catch (Throwable error) {
                Log.e(CoexModule.TAG, "wifi poll assist failed", error);
            }
        }, "MiAirDropWifiPoll");
        t.setDaemon(true);
        t.start();
        return t;
    }

    private void hookObserver(BroadcastReceiver receiver) {
        if (observerHooked) return;
        observerHooked = true;
        try {
            Method onReceive = receiver.getClass().getDeclaredMethod(
                    "onReceive", Context.class, Intent.class);
            module.hook(onReceive)
                    .setId("wifi_monitor_receiver_observer")
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(chain -> {
                        try {
                            Intent intent = (Intent) chain.getArg(1);
                            String action = intent != null ? intent.getAction() : null;
                            if (ACTION_STATE.equals(action)) {
                                Object info = intent.getParcelableExtra("networkInfo");
                                String state = "null";
                                if (info instanceof NetworkInfo) {
                                    state = ((NetworkInfo) info).getDetailedState().name();
                                }
                                Log.i(CoexModule.TAG, "wifi receiver onReceive STATE_CHANGE state="
                                        + state + " thread=" + Thread.currentThread().getName());
                            }
                        } catch (Throwable error) {
                            Log.e(CoexModule.TAG, "wifi receiver observer error", error);
                        }
                        return chain.proceed();
                    });
            Log.i(CoexModule.TAG, "wifi receiver observer hooked=" + onReceive);
        } catch (Throwable error) {
            Log.w(CoexModule.TAG, "wifi receiver observer hook failed: " + error);
        }
    }

    private static Object findHolder(Object awdl) throws Exception {
        if (awdl == null) return null;
        for (Field holderField : awdl.getClass().getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(holderField.getModifiers())
                    || holderField.getType().isPrimitive()) {
                continue;
            }
            holderField.setAccessible(true);
            Object holder = holderField.get(awdl);
            if (holder == null || holder instanceof BroadcastReceiver) continue;
            if (findReceiver(holder) != null) return holder;
        }
        return null;
    }

    private static BroadcastReceiver findReceiver(Object holder) throws Exception {
        if (holder == null) return null;
        for (Field field : holder.getClass().getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(field.getModifiers())) continue;
            if (!BroadcastReceiver.class.isAssignableFrom(field.getType())) continue;
            field.setAccessible(true);
            Object value = field.get(holder);
            if (value instanceof BroadcastReceiver) {
                return (BroadcastReceiver) value;
            }
        }
        return null;
    }

    private synchronized Handler handler() {
        if (thread == null) {
            thread = new HandlerThread("MiAirDropWifiMonitor");
            thread.setDaemon(true);
            thread.start();
        }
        return new Handler(thread.getLooper());
    }
}
