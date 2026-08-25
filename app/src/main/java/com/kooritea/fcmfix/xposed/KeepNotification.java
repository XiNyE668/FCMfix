package com.kooritea.fcmfix.xposed;

import android.service.notification.NotificationListenerService;

import com.kooritea.fcmfix.libxposed.XC_MethodHook;
import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.libxposed.XposedHelpers;

import java.lang.reflect.Method;

public class KeepNotification extends XposedModule {

    public KeepNotification(ClassLoader classLoader) {
        super(classLoader);
        try {
            startHook();
        } catch (Throwable e) {
            printLog("NotificationManagerService.cancelAllNotificationsInt hook unavailable: " + e.getMessage());
        }
    }

    /**
     * Android 16 LineageOS currently uses an 8-argument cancelAllNotificationsInt
     * signature, but identify package/reason by parameter types instead of relying
     * only on SDK-version-specific hard-coded indexes.
     */
    protected void startHook() {
        Class<?> clazz = XposedHelpers.findClass(
                "com.android.server.notification.NotificationManagerService", classLoader);

        Method targetMethod = null;
        for (Method method : clazz.getDeclaredMethods()) {
            if (!"cancelAllNotificationsInt".equals(method.getName())) {
                continue;
            }
            if (targetMethod == null
                    || targetMethod.getParameterCount() < method.getParameterCount()) {
                targetMethod = method;
            }
        }
        if (targetMethod == null) {
            throw new NoSuchMethodError(clazz.getName() + "#cancelAllNotificationsInt");
        }

        Class<?>[] types = targetMethod.getParameterTypes();
        int pkgIndex = -1;
        int reasonIndex = -1;

        // The first String is package name; a later String, when present, is channelId.
        for (int i = 0; i < types.length; i++) {
            if (pkgIndex < 0 && types[i] == String.class) {
                pkgIndex = i;
            }
        }
        // In AOSP/LineageOS the cancellation reason is the final int parameter.
        for (int i = types.length - 1; i >= 0; i--) {
            if (types[i] == int.class) {
                reasonIndex = i;
                break;
            }
        }

        if (pkgIndex < 0 || reasonIndex < 0) {
            throw new NoSuchMethodError("Unable to resolve package/reason parameters");
        }

        final int finalPkgIndex = pkgIndex;
        final int finalReasonIndex = reasonIndex;
        printLog("KeepNotification hook: args=" + targetMethod.getParameterCount()
                + ", pkg=" + pkgIndex + ", reason=" + reasonIndex);

        XposedBridge.hookMethod(targetMethod, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (!isBootComplete || context == null) {
                    return;
                }
                if (finalPkgIndex >= param.args.length || finalReasonIndex >= param.args.length) {
                    return;
                }
                if (!(param.args[finalPkgIndex] instanceof String)
                        || !(param.args[finalReasonIndex] instanceof Integer)) {
                    return;
                }

                String packageName = (String) param.args[finalPkgIndex];
                int reason = (Integer) param.args[finalReasonIndex];
                if (!getBooleanConfig("disableAutoCleanNotification", false)
                        || !targetIsAllow(packageName)) {
                    return;
                }

                if (reason == NotificationListenerService.REASON_PACKAGE_CHANGED
                        || reason == 10020 || reason == 10021) {
                    printLog("Keep notification for " + packageName + ", reason=" + reason, true);
                    param.setResult(null);
                }
            }
        });
    }
}
