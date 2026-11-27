# Pulse Health (Android APK Project)

## Features Wired to Native Android APIs
- **Water Intake & Reminders**: Dark Apple-style hydration tracker backed by Android `WorkManager` periodic notifications and `VibratorManager` haptics.
- **All-Day Step Counter**: Uses Android hardware `Sensor.TYPE_STEP_COUNTER` with automatic daily midnight reset.
- **Walk & Run GPS Tracking**: Uses `FusedLocationProviderClient` inside a `ForegroundService` (`ACCESS_FINE_LOCATION`) with accuracy filtering (<= 30m) so routes, pace, speed, and distance stay accurate even with the screen off.

## Get Your Installable APK in 2 Minutes (No Android Studio Needed)
1. Create a new free repository on GitHub and upload the unzipped files (including `.github/workflows/build-apk.yml`).
2. Open the **Actions** tab on GitHub — the **Build Android APK** workflow runs automatically.
3. Click the finished run and download **PulseHealth-APK** (`app-debug.apk`), then install it on your Android phone.
