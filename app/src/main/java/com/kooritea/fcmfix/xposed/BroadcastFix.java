package com.kooritea.fcmfix.xposed;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.kooritea.fcmfix.libxposed.XC_MethodHook;
import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.libxposed.XposedHelpers;
import com.kooritea.fcmfix.util.IceboxUtils;

import java.lang.reflect.Method;

public class BroadcastFix extends XposedModule {

    public BroadcastFix(ClassLoader classLoader) {
        super(classLoader);
        try {
            startHookBroadcastIntentLocked();
        } catch (Throwable e) {
            printLog("core broadcast hook error: " + e);
        }

        // Optional diagnostic feature. Failure here must never disable the core FCM fix.
        try {
            startHookScheduleResultTo();
        } catch (Throwable e) {
            printLog("scheduleResultTo hook unavailable: " + e.getMessage());
        }
    }

    /**
     * Android 16 moved/expanded broadcast internals over time. Do not depend on
     * hard-coded parameter positions: hook every broadcastIntentLocked overload
     * that actually contains an Intent parameter and discover that parameter by type.
     */
    protected void startHookBroadcastIntentLocked() {
        Class<?> targetClass = null;

        if (Build.VERSION.SDK_INT >= 35) {
            targetClass = XposedHelpers.findClassIfExists(
                    "com.android.server.am.BroadcastController", classLoader);
        }
        if (targetClass == null) {
            targetClass = XposedHelpers.findClassIfExists(
                    "com.android.server.am.ActivityManagerService", classLoader);
        }
        if (targetClass == null) {
            throw new NoSuchMethodError("BroadcastController/ActivityManagerService");
        }

        int hooked = 0;
        for (Method method : targetClass.getDeclaredMethods()) {
            if (!"broadcastIntentLocked".equals(method.getName())) {
                continue;
            }
            int intentIndex = findIntentParameter(method);
            if (intentIndex < 0) {
                continue;
            }
            hookBroadcastMethod(method, intentIndex);
            hooked++;
        }

        if (hooked == 0) {
            throw new NoSuchMethodError(targetClass.getName() + "#broadcastIntentLocked(Intent...)");
        }

        printLog("Android API: " + Build.VERSION.SDK_INT);
        printLog("core broadcast hooks active: " + hooked + " on " + targetClass.getName());
    }

    private int findIntentParameter(Method method) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (Intent.class.isAssignableFrom(types[i])) {
                return i;
            }
        }
        return -1;
    }

    private void hookBroadcastMethod(Method method, int intentIndex) {
        printLog("hook broadcastIntentLocked: args=" + method.getParameterCount()
                + ", intent=" + intentIndex);

        XposedBridge.hookMethod(method, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isBootComplete || context == null) {
                    return;
                }
                if (intentIndex >= param.args.length || !(param.args[intentIndex] instanceof Intent)) {
                    return;
                }

                Intent intent = (Intent) param.args[intentIndex];
                if (!isFCMIntent(intent)) {
                    return;
                }

                String target = getTargetPackage(intent);
                if (target == null || !targetIsAllow(target)) {
                    return;
                }

                // Android 16 BroadcastController adds FLAG_EXCLUDE_STOPPED_PACKAGES later.
                // Intent.isExcludingStopped() only treats EXCLUDE-alone as exclusion, so keeping
                // INCLUDE set here continues to allow delivery to a stopped target application.
                if ((intent.getFlags() & Intent.FLAG_INCLUDE_STOPPED_PACKAGES) == 0) {
                    intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
                    printLog("Allow stopped-app FCM broadcast: " + target, true);
                }

                // IceBox support is best-effort. Do not replace the system_server method result
                // (broadcastIntentLocked returns int on modern Android); doing so with a Boolean
                // could corrupt the call on Android 16.
                if (getBooleanConfig("includeIceBoxDisableApp", false)
                        && !IceboxUtils.isAppEnabled(context, target)) {
                    try {
                        IceboxUtils.activeApp(context, target);
                        printLog("Requested IceBox activation: " + target, true);
                    } catch (Throwable t) {
                        printLog("IceBox activation failed: " + target + " " + t.getMessage(), true);
                    }
                }

                // No-op on AOSP/LineageOS; active only when the Oplus hook has initialized.
                OplusProxyFix.unfreeze(target);
            }
        });
    }

    private String getTargetPackage(Intent intent) {
        if (intent.getComponent() != null) {
            return intent.getComponent().getPackageName();
        }
        return intent.getPackage();
    }

    /**
     * Android 16 LineageOS uses BroadcastQueueImpl.scheduleResultTo(BroadcastRecord).
     * Keep older class names as fallbacks for Android 10-15.
     */
    protected void startHookScheduleResultTo() {
        String[] classNames = new String[] {
                "com.android.server.am.BroadcastQueueImpl",
                "com.android.server.am.BroadcastQueueModernImpl"
        };

        Method target = null;
        String targetClassName = null;
        for (String className : classNames) {
            Class<?> clazz = XposedHelpers.findClassIfExists(className, classLoader);
            if (clazz == null) {
                continue;
            }
            for (Method method : clazz.getDeclaredMethods()) {
                if ("scheduleResultTo".equals(method.getName())
                        && method.getParameterCount() == 1) {
                    target = method;
                    targetClassName = className;
                    break;
                }
            }
            if (target != null) {
                break;
            }
        }

        if (target == null) {
            throw new NoSuchMethodError("BroadcastQueue*.scheduleResultTo");
        }

        final Method hookTarget = target;
        final String hookClass = targetClassName;
        XposedBridge.hookMethod(hookTarget, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isBootComplete || context == null || param.args.length == 0 || param.args[0] == null) {
                    return;
                }
                if (!getBooleanConfig("noResponseNotification", false)) {
                    return;
                }

                try {
                    Object record = param.args[0];
                    Object resultTo = XposedHelpers.getObjectField(record, "resultTo");
                    Object rawIntent = XposedHelpers.getObjectField(record, "intent");
                    Object rawResultCode = XposedHelpers.getObjectField(record, "resultCode");
                    if (resultTo == null || !(rawIntent instanceof Intent) || !(rawResultCode instanceof Integer)) {
                        return;
                    }

                    Intent intent = (Intent) rawIntent;
                    if (!isFCMIntent(intent)) {
                        return;
                    }

                    int resultCode = (Integer) rawResultCode;
                    String packageName = getTargetPackage(intent);
                    if (packageName == null || !targetIsAllow(packageName)
                            || resultCode == Activity.RESULT_OK) {
                        return;
                    }

                    notifyNoResponse(packageName);
                } catch (Throwable e) {
                    printLog("scheduleResultTo diagnostics failed: " + e.getMessage());
                }
            }
        });

        printLog("no-response diagnostics hook: " + hookClass + "#scheduleResultTo");
    }

    private void notifyNoResponse(String packageName) {
        try {
            Intent notifyIntent = context.getPackageManager().getLaunchIntentForPackage(packageName);
            if (notifyIntent == null) {
                printLog("Unable to obtain launcher intent: " + packageName, false);
                return;
            }

            notifyIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pendingIntent = PendingIntent.getActivity(
                    context,
                    packageName.hashCode(),
                    notifyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            NotificationManagerCompat notificationManager = NotificationManagerCompat.from(context);
            createFcmfixChannel(notificationManager);
            NotificationCompat.Builder notification = new NotificationCompat.Builder(context, "FCMfix")
                    .setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("FCM message not acknowledged")
                    .setContentText(packageName)
                    .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                    .setContentIntent(pendingIntent)
                    .setAutoCancel(true);

            Bitmap icon = getAppIcon(packageName);
            if (icon != null) {
                notification.setLargeIcon(icon);
            }
            notificationManager.notify((int) System.currentTimeMillis(), notification.build());
        } catch (Throwable e) {
            printLog("Unable to show FCM response notification: " + e.getMessage(), false);
        }
    }

    private static Bitmap getAppIcon(String packageName) {
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo appInfo = pm.getApplicationInfo(packageName, 0);
            Drawable drawable = pm.getApplicationIcon(appInfo);
            if (drawable instanceof BitmapDrawable) {
                return ((BitmapDrawable) drawable).getBitmap();
            }

            int width = Math.max(1, drawable.getIntrinsicWidth());
            int height = Math.max(1, drawable.getIntrinsicHeight());
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            drawable.setBounds(0, 0, width, height);
            drawable.draw(new android.graphics.Canvas(bitmap));
            return bitmap;
        } catch (Throwable e) {
            return null;
        }
    }
}
