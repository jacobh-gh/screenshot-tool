# Screenshot Toolbar

**Profile target: Main profile AND Private Space (dual install)** — no Google
Play dependency. Sideloaded debug build via ADB. No root required.

Recreates the Samsung One UI "screenshot taken" flow on GrapheneOS: the moment
a screenshot is taken, a floating toolbar pops up with the thumbnail and
instant **Crop / Share / Delete** actions. Crop opens a minimal editor scoped
to that one screenshot — no gallery digging. Phase 2 (not built yet) will add
"capture more" scroll capture; see `research/`.

## How it works

A foreground service watches `MediaStore.Images` for new files in
`Screenshots/`. On detection it shows a floating toolbar
(`SYSTEM_ALERT_WINDOW`) or, if the overlay permission isn't granted, a
heads-up notification with the same actions.

**Private Space:** screenshots of Private Space apps are saved by the OS into
the *Private Space profile's own* storage (verified on-device — see
`research/grapheneos-overlay-notes.md`), which main-profile apps cannot read.
The app is therefore installed in **both profiles**; each instance watches
only its own profile's MediaStore and nothing crosses the boundary in either
direction.

Cropped copies are saved to `Pictures/Cropped/` (deliberately not
`Pictures/Screenshots/`, which would re-trigger the popup).

## Build & install

```bash
source ../../scripts/android-env.sh   # adb + sdkmanager on PATH
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Private Space copy (sideloaded apps don't appear in the Settings
# "Install available apps" list; Private Space must be unlocked):
adb shell pm install-existing --user 10 dev.jacob.screenshottoolbar
```

`adb install -r` upgrades both profiles' copies once the Private Space copy
exists. Find the Private Space user id with `adb shell pm list users` if it
isn't 10.

Toolchain: system JDK 25, Android SDK cmdline-tools under `~/Android/Sdk`
(`platforms;android-36` + `android-37`, `build-tools;36.1.0`,
`platform-tools`), Gradle via the checked-in wrapper, AGP 9.x with built-in
Kotlin (no standalone Kotlin Gradle plugin). No Android Studio needed.

Run unit tests: `./gradlew :app:testDebugUnitTest`

## Permissions & why

| Permission | Why |
|---|---|
| Photos/media (`READ_MEDIA_IMAGES`) | Detect + read new screenshots ("Allow all" needed) |
| Notifications | Foreground-service notice + popup fallback |
| Foreground service (`specialUse`) | Keep the MediaStore observer alive |
| Display over other apps (optional) | The floating toolbar; falls back to notification without it |
| Run at startup (optional) | Restart detection after reboot, only if enabled in-app |

Deleting/overwriting a screenshot always goes through the system's per-file
confirmation dialog (`MediaStore.createDeleteRequest`/`createWriteRequest`) —
the app never gets blanket write access. No accessibility service, no network.

## GrapheneOS notes

- Built and tested on a Pixel 9 Pro XL, GrapheneOS 2026060101 (Android 16
  QPR2 base, API 36).
- During development the overlay permission was granted via
  `adb shell appops set --user 0 dev.jacob.screenshottoolbar SYSTEM_ALERT_WINDOW allow`;
  the in-app "Overlay" row deep-links to the Settings toggle for the normal
  path.
- Known limitation: starting the service on boot may be deferred/blocked by
  Android's boot-time FGS restrictions (untested); the Quick Settings tile is
  the manual fallback.
