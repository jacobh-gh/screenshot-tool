# Screenshot Toolbar

**Profile target: Main profile ONLY — do NOT install in Private Space.** No
Google Play dependency. Sideloaded debug build via ADB. No root required.

Recreates the Samsung One UI "screenshot taken" flow on GrapheneOS: the moment
a screenshot is taken, a floating toolbar pops up with the thumbnail and
instant **Crop / Share / Delete / Capture more** actions. Crop opens a minimal
editor scoped to that screenshot — no gallery digging. "Capture more" extends
the screenshot down a scrollable view by stitching frames.

## How it works

Two cooperating pieces, both in the main profile:

- A foreground **detection service** watches `MediaStore.Images` for new
  `Screenshots/` files and shows the floating toolbar
  (`SYSTEM_ALERT_WINDOW`; falls back to a heads-up notification).
- An **accessibility service** (optional, for capture more + hiding the system
  screenshot chrome). When it's enabled it becomes the popup trigger for *all*
  screenshots — including Private Space ones — because it sees the SystemUI
  screenshot preview regardless of profile.

**Private Space:** accessibility services only bind for the foreground/primary
user, never for a profile (confirmed via `dumpsys accessibility` — see
`research/grapheneos-overlay-notes.md`). So the app is **main-profile only**;
there is no point installing it in Private Space and it must not be. The
main-profile accessibility service can still see/scroll/capture a foreground
Private Space app, so **Capture more works for Private Space apps** — the
stitched result is saved to the *main* profile's `Pictures/Screenshots`
(accessibility runs there). The original Private Space screenshot itself stays
in Private Space storage and isn't readable by us, so for those the toolbar
offers Capture more / a single-frame Crop rather than acting on the original.

Cropped copies are saved to `Pictures/Cropped/`; stitched long screenshots to
`Pictures/Screenshots/`.

## Build & install

```bash
source ../../scripts/android-env.sh   # adb + sdkmanager on PATH
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk   # main profile only
```

Do **not** run `pm install-existing --user <private-space>` — the app is
main-profile only (see Private Space note above). If it ever shows up in
Private Space, uninstall it there: `adb uninstall --user <id> dev.jacob.screenshottoolbar`.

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
