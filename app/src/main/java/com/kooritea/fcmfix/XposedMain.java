package com.kooritea.fcmfix;

import com.kooritea.fcmfix.libxposed.XposedBridge;
import com.kooritea.fcmfix.xposed.AutoStartFix;
import com.kooritea.fcmfix.xposed.BroadcastFix;
import com.kooritea.fcmfix.xposed.KeepNotification;
import com.kooritea.fcmfix.xposed.MiuiLocalNotificationFix;
import com.kooritea.fcmfix.xposed.OplusProxyFix;
import com.kooritea.fcmfix.xposed.PowerkeeperFix;
import com.kooritea.fcmfix.xposed.ReconnectManagerFix;
import com.kooritea.fcmfix.xposed.XposedModule;

import io.github.libxposed.api.XposedModuleInterface;

public class XposedMain extends io.github.libxposed.api.XposedModule {

    @Override
    public void onSystemServerStarting(SystemServerStartingParam param) {
        XposedBridge.init(this);
        XposedModule.setSelfPackageName("android");

        ClassLoader classLoader = param.getClassLoader();
        XposedBridge.log("[FCMfix] Android API=" + android.os.Build.VERSION.SDK_INT + " system_server init");

        // Core AOSP/LineageOS hooks. These are always required.
        XposedBridge.log("[FCMfix] core: BroadcastController/ActivityManagerService");
        new BroadcastFix(classLoader);

        XposedBridge.log("[FCMfix] core: NotificationManagerService");
        new KeepNotification(classLoader);

        // Avoid probing every OEM-only class on AOSP/LineageOS. This reduces
        // reflection overhead and noisy LSPosed logs while preserving OEM fixes.
        boolean hasMiui = hasAnyClass(classLoader,
                "com.android.server.am.BroadcastQueueInjector",
                "com.android.server.am.BroadcastQueueModernStubImpl",
                "com.miui.server.smartpower.SmartPowerPolicyManager",
                "com.android.server.notification.NotificationManagerServiceInjector");

        boolean hasOplus = hasAnyClass(classLoader,
                "com.android.server.am.OplusAppStartupManager",
                "com.android.server.am.OplusProxyBroadcast",
                "com.android.server.power.OplusProxyWakeLock");

        if (hasMiui) {
            XposedBridge.log("[FCMfix] OEM detected: MIUI/HyperOS");
            new MiuiLocalNotificationFix(classLoader);
            new AutoStartFix(classLoader);
        }

        if (hasOplus) {
            XposedBridge.log("[FCMfix] OEM detected: ColorOS/OxygenOS");
            if (!hasMiui) {
                new AutoStartFix(classLoader);
            }
            new OplusProxyFix(classLoader);
        }

        if (!hasMiui && !hasOplus) {
            XposedBridge.log("[FCMfix] AOSP/LineageOS mode: OEM hooks skipped");
        }

        // Activate configuration callbacks only after all system_server modules exist.
        XposedModule.activate();
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        XposedBridge.init(this);

        if ("com.google.android.gms".equals(param.getPackageName()) && param.isFirstPackage()) {
            XposedModule.setSelfPackageName("com.google.android.gms");
            XposedBridge.log("[FCMfix] GMS ready: initialize FCM reconnect/heartbeat compatibility");
            try {
                new ReconnectManagerFix(param.getClassLoader());
                XposedModule.activate();
            } catch (Throwable t) {
                XposedBridge.log("[FCMfix] GMS hook initialization failed: " + t);
            }
        }

        if ("com.miui.powerkeeper".equals(param.getPackageName()) && param.isFirstPackage()) {
            XposedModule.setSelfPackageName("com.miui.powerkeeper");
            XposedBridge.log("[FCMfix] MIUI PowerKeeper ready");
            try {
                new PowerkeeperFix(param.getClassLoader());
                XposedModule.activate();
            } catch (Throwable t) {
                XposedBridge.log("[FCMfix] PowerKeeper hook initialization failed: " + t);
            }
        }
    }

    private static boolean hasAnyClass(ClassLoader classLoader, String... names) {
        for (String name : names) {
            try {
                Class.forName(name, false, classLoader);
                return true;
            } catch (Throwable ignored) {
            }
        }
        return false;
    }
}
