package com.kooritea.fcmfix.xposed;

import android.annotation.SuppressLint;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.UserManager;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.kooritea.fcmfix.libxposed.XC_MethodHook;
import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.libxposed.XposedHelpers;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;

import static android.content.Context.NOTIFICATION_SERVICE;

public abstract class XposedModule {
    private static String selfPackageName = "UNKNOWN";

    protected final ClassLoader classLoader;
    public static Set<String> allowList = null;
    static final String TAG = "FCMfix";
    private static final HashMap<String, Object> config = new HashMap<>();

    @SuppressLint("StaticFieldLeak")
    protected static Context context = null;
    private static ClassLoader hostClassLoader = null;
    private static final ArrayList<XposedModule> instances = new ArrayList<>();
    private static boolean isInitReceiver = false;
    private static boolean configReadyDispatched = false;
    public static boolean isBootComplete = false;
    private static Thread loadConfigThread = null;

    protected XposedModule(final ClassLoader classLoader) {
        this.classLoader = classLoader;
        instances.add(this);
        if (hostClassLoader == null) {
            hostClassLoader = classLoader;
        }
        if (instances.size() == 1) {
            initContext(classLoader);
        }
    }

    public static void setSelfPackageName(String packageName) {
        selfPackageName = packageName;
    }

    /**
     * Called by the libxposed entry point only after host-specific module constructors
     * have finished. This avoids invoking subclass callbacks from the base constructor.
     */
    public static synchronized void activate() {
        if (configReadyDispatched) {
            return;
        }
        if (context == null && hostClassLoader != null) {
            tryResolveContextNow(hostClassLoader);
        }
        if (isContextUnlocked()) {
            callAllOnCanReadConfig();
        }
    }

    /**
     * On Android 16/system_server there may be no later ContextWrapper.attachBaseContext
     * callback after the module is loaded. Try ActivityThread immediately first and retain the
     * historical attachBaseContext hook as a fallback.
     */
    private static void initContext(final ClassLoader classLoader) {
        tryResolveContextNow(classLoader);

        if (context != null) {
            return;
        }

        try {
            XposedHelpers.findAndHookMethod("android.content.ContextWrapper", classLoader,
                    "attachBaseContext", Context.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (context == null && param.thisObject instanceof Context) {
                                acceptContext((Context) param.thisObject);
                                activate();
                            }
                        }
                    });
        } catch (Throwable e) {
            printLog("Context fallback hook failed: " + e.getMessage());
        }
    }

    private static boolean tryResolveContextNow(ClassLoader classLoader) {
        if (context != null) {
            return true;
        }
        try {
            Class<?> activityThread = XposedHelpers.findClass("android.app.ActivityThread", classLoader);

            Object application = null;
            try {
                application = XposedHelpers.callStaticMethod(activityThread, "currentApplication");
            } catch (Throwable ignored) {
            }
            if (application instanceof Context) {
                acceptContext((Context) application);
                return true;
            }

            Object thread = XposedHelpers.callStaticMethod(activityThread, "currentActivityThread");
            if (thread != null) {
                Object systemContext = XposedHelpers.callMethod(thread, "getSystemContext");
                if (systemContext instanceof Context) {
                    acceptContext((Context) systemContext);
                    return true;
                }
            }
        } catch (Throwable e) {
            printLog("Immediate context lookup unavailable: " + e.getMessage());
        }
        return false;
    }

    private static synchronized void acceptContext(Context candidate) {
        if (context != null || candidate == null) {
            return;
        }
        context = candidate;
        printLog("Context ready: " + context.getPackageName());

        if (!isContextUnlocked()) {
            try {
                IntentFilter filter = new IntentFilter(Intent.ACTION_USER_UNLOCKED);
                if (Build.VERSION.SDK_INT >= 33) {
                    context.registerReceiver(unlockBroadcastReceive, filter, Context.RECEIVER_EXPORTED);
                } else {
                    context.registerReceiver(unlockBroadcastReceive, filter);
                }
            } catch (Throwable e) {
                printLog("USER_UNLOCKED receiver registration failed: " + e.getMessage());
            }
        }
    }

    private static boolean isContextUnlocked() {
        if (context == null) {
            return false;
        }
        try {
            UserManager userManager = context.getSystemService(UserManager.class);
            return userManager != null && userManager.isUserUnlocked();
        } catch (Throwable e) {
            return false;
        }
    }

    private static synchronized void callAllOnCanReadConfig() {
        if (configReadyDispatched) {
            return;
        }
        configReadyDispatched = true;
        initReceiver();

        if ("android".equals(getSelfPackageName())) {
            new Thread(() -> {
                try {
                    Thread.sleep(60000);
                    isBootComplete = true;
                    printLog("Boot Complete / hooks active");
                } catch (Throwable e) {
                    printLog(String.valueOf(e.getMessage()));
                }
            }, "FCMfix-BootGuard").start();
        } else {
            isBootComplete = true;
        }

        for (XposedModule instance : new ArrayList<>(instances)) {
            try {
                instance.onCanReadConfig();
            } catch (Throwable e) {
                printLog(String.valueOf(e.getMessage()));
            }
        }
    }

    protected void onCanReadConfig() throws Throwable {
    }

    protected static void printLog(String text) {
        printLog(text, false);
    }

    protected static void printLog(String text, Boolean isDiagnosticsLog) {
        if (text == null) {
            text = "null";
        }
        Log.d(TAG, text);
        if (isDiagnosticsLog && context != null) {
            Intent log = new Intent("com.kooritea.fcmfix.log");
            log.putExtra("text", "[" + getSelfPackageName() + "]" + text);
            try {
                context.sendBroadcast(log);
            } catch (Throwable e) {
                XposedBridge.log("[FCMfix] [" + getSelfPackageName() + "]" + text);
            }
        } else {
            XposedBridge.log("[FCMfix] [" + getSelfPackageName() + "]" + text);
        }
    }

    protected void checkUserDeviceUnlockAndUpdateConfig() {
        if (isContextUnlocked()) {
            try {
                onUpdateConfig();
            } catch (Throwable e) {
                printLog("Update configuration failed: " + e.getMessage());
            }
        }
    }

    private static final BroadcastReceiver unlockBroadcastReceive = new BroadcastReceiver() {
        @Override
        public void onReceive(Context receiverContext, Intent intent) {
            if (Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())) {
                try {
                    context.unregisterReceiver(unlockBroadcastReceive);
                } catch (Throwable ignored) {
                }
                activate();
            }
        }
    };

    protected boolean targetIsAllow(String packageName) {
        if (packageName == null) {
            return false;
        }
        if (config.get("init") == null) {
            checkUserDeviceUnlockAndUpdateConfig();
        }
        if ("com.kooritea.fcmfix".equals(packageName)) {
            return true;
        }
        return allowList != null && allowList.contains(packageName);
    }

    protected boolean getBooleanConfig(String key, boolean defaultValue) {
        if (config.get("init") == null) {
            checkUserDeviceUnlockAndUpdateConfig();
        }
        if (config.get("init") == null) {
            return defaultValue;
        }
        Object value = config.get(key);
        return value instanceof Boolean ? (Boolean) value : defaultValue;
    }

    protected static synchronized void onUpdateConfig() {
        if (loadConfigThread != null) {
            return;
        }
        loadConfigThread = new Thread(() -> {
            try {
                SharedPreferences remotePreferences = XposedBridge.getRemotePreferences("config");
                if (remotePreferences == null) {
                    throw new IllegalStateException("remotePreferences is unavailable");
                }
                Set<String> remoteAllowList = remotePreferences.getStringSet(
                        "allowList", allowList == null ? new HashSet<>() : allowList);
                allowList = remoteAllowList == null ? new HashSet<>() : new HashSet<>(remoteAllowList);
                if ("android".equals(getSelfPackageName())) {
                    printLog("[Modern Xposed API] allowList size: " + allowList.size());
                }
                config.put("disableAutoCleanNotification",
                        remotePreferences.getBoolean("disableAutoCleanNotification", false));
                config.put("includeIceBoxDisableApp",
                        remotePreferences.getBoolean("includeIceBoxDisableApp", false));
                config.put("noResponseNotification",
                        remotePreferences.getBoolean("noResponseNotification", false));
                config.put("init", true);
            } catch (Throwable e) {
                printLog("Failed to read configuration via modern Xposed API: " + e.getMessage());
            } finally {
                loadConfigThread = null;
            }
        }, "FCMfix-Config");
        loadConfigThread.start();
    }

    private static void onUninstallFcmfix() {
        if (context == null) {
            return;
        }
        NotificationManager notificationManager =
                (NotificationManager) context.getSystemService(NOTIFICATION_SERVICE);
        if (notificationManager == null) {
            return;
        }
        NotificationChannel channel = notificationManager.getNotificationChannel("fcmfix");
        if (channel != null) {
            notificationManager.deleteNotificationChannel(channel.getId());
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private static synchronized void initReceiver() {
        if (isInitReceiver || context == null) {
            return;
        }
        isInitReceiver = true;

        IntentFilter updateConfigFilter = new IntentFilter("com.kooritea.fcmfix.update.config");
        BroadcastReceiver updateConfigReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context receiverContext, Intent intent) {
                if ("com.kooritea.fcmfix.update.config".equals(intent.getAction())) {
                    onUpdateConfig();
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(updateConfigReceiver, updateConfigFilter,
                        Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(updateConfigReceiver, updateConfigFilter);
            }
        } catch (Throwable e) {
            printLog("Config receiver registration failed: " + e.getMessage());
        }

        IntentFilter uninstallFilter = new IntentFilter(Intent.ACTION_PACKAGE_REMOVED);
        uninstallFilter.addDataScheme("package");
        BroadcastReceiver uninstallReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context receiverContext, Intent intent) {
                if (!Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction()) || intent.getData() == null) {
                    return;
                }
                if (!"com.kooritea.fcmfix".equals(intent.getData().getSchemeSpecificPart())) {
                    return;
                }
                Bundle extras = intent.getExtras();
                if (extras != null && extras.getBoolean(Intent.EXTRA_REPLACING, false)) {
                    return;
                }
                onUninstallFcmfix();
                if ("android".equals(getSelfPackageName())) {
                    printLog("FCMfix uninstalled; system_server hooks stop after reboot.");
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(uninstallReceiver, uninstallFilter,
                        Context.RECEIVER_EXPORTED);
            } else {
                context.registerReceiver(uninstallReceiver, uninstallFilter);
            }
        } catch (Throwable e) {
            printLog("Uninstall receiver registration failed: " + e.getMessage());
        }
    }

    protected void sendNotification(String title) {
        sendNotification(title, null, null);
    }

    protected void sendNotification(String title, String content) {
        sendNotification(title, content, null);
    }

    @SuppressLint("MissingPermission")
    protected void sendNotification(String title, String content, PendingIntent pendingIntent) {
        if (context == null) {
            return;
        }
        printLog(title, false);
        title = "[FCMfix]" + title;
        NotificationManagerCompat notificationManager = NotificationManagerCompat.from(context);
        createFcmfixChannel(notificationManager);
        NotificationCompat.Builder notification = new NotificationCompat.Builder(context, "FCMfix")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentTitle(title)
                .setContentText(content)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT);
        if (pendingIntent != null) {
            notification.setContentIntent(pendingIntent).setAutoCancel(true);
        }
        notificationManager.notify((int) System.currentTimeMillis(), notification.build());
    }

    protected void createFcmfixChannel(NotificationManagerCompat notificationManager) {
        if (notificationManager.getNotificationChannel("FCMfix") == null) {
            NotificationChannel channel = new NotificationChannel(
                    "FCMfix", "FCMfix", NotificationManager.IMPORTANCE_HIGH);
            channel.setDescription("[Xposed] FCMfix");
            notificationManager.createNotificationChannel(channel);
        }
    }

    protected boolean isFCMAction(String action) {
        return action != null && (action.endsWith(".android.c2dm.intent.RECEIVE")
                || "com.google.firebase.MESSAGING_EVENT".equals(action)
                || "com.google.firebase.INSTANCE_ID_EVENT".equals(action));
    }

    protected boolean isFCMIntent(Intent intent) {
        return intent != null && isFCMAction(intent.getAction());
    }

    protected static String getSelfPackageName() {
        return selfPackageName;
    }
}
