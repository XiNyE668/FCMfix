# FCMfix (Android 10-16)

FCMfix lets FCM/GCM wake a stopped target application so it can receive push messages and post notifications.

This fork contains an Android 16 / LineageOS 23.2 compatibility pass while retaining the original Android 10-15 and OEM-specific behavior.

## Android 16 / LineageOS 23.2 changes

- Targets Android 16 (targetSdk 36) and keeps compileSdk 37.
- Hooks `BroadcastController.broadcastIntentLocked(...)` on Android 15/16 by discovering the `Intent` argument by type instead of relying on a single hard-coded argument index.
- Keeps `FLAG_INCLUDE_STOPPED_PACKAGES` set for selected FCM targets. Android 16 may also add `FLAG_EXCLUDE_STOPPED_PACKAGES`; Android's `Intent.isExcludingStopped()` treats the INCLUDE+EXCLUDE combination as not excluding stopped packages.
- Removes the unsafe Android 16 behavior of replacing the modern `broadcastIntentLocked` integer return value with a Boolean when IceBox support is enabled.
- Supports Android 16 `BroadcastQueueImpl.scheduleResultTo(BroadcastRecord)` for the optional no-response diagnostic path.
- Resolves `NotificationManagerService.cancelAllNotificationsInt(...)` package and reason parameters dynamically for Android 16.
- Adds an immediate `ActivityThread` context lookup with `attachBaseContext` fallback so system_server/GMS configuration initialization is more reliable on modern Android.
- Skips MIUI/HyperOS and Oplus-only reflection probes on AOSP/LineageOS while preserving those hooks on matching ROMs.
- Aligns modern Xposed metadata to libxposed API 102.
- Adds `com.google.android.gms` to the recommended LSPosed scope for the optional GMS reconnect/heartbeat functionality.

## Features

- Allow selected applications to receive FCM/GCM broadcasts while stopped.
- Prevent Android from automatically removing selected apps' notifications when the package changes/stops (optional).
- IceBox activation support (optional).
- GMS heartbeat/reconnection tools (optional; depends on the installed GMS implementation/version).
- MIUI/HyperOS auto-start and notification compatibility.
- OxygenOS/ColorOS proxy/unfreeze compatibility.

## Recommended LSPosed scope

For LineageOS / AOSP:

- `System Framework` (`system`)
- `Google Play services` (`com.google.android.gms`) if you use reconnect/heartbeat features

For MIUI/HyperOS also select:

- `com.miui.powerkeeper`

After changing module scope or configuration, reboot before evaluating push behavior.

## About FCM

FCM maintains the push connection through Google Play services. The application server sends a message to Google, Google Play services receives it and dispatches a broadcast/service event to the target application. FCMfix primarily addresses the stopped-package broadcast path that can otherwise produce behavior equivalent to `Failed to broadcast to stopped app`.

## Notes

FCMfix does not replace Android battery/background policy configuration. On non-OEM ROMs, selected apps may still need battery optimization disabled when their own background behavior requires it.
