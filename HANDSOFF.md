<!--
SPDX-License-Identifier: Apache-2.0
Copyright 2026 Peter Adel / AirPilot Contributors
https://github.com/0PeterAdel/airpilot
HandsOff note: this file documents the HandsOff changes. Original LICENSE/NOTICE are retained unchanged.
-->

# HandsOff — what was changed and how it is built

HandsOff is a personal rebrand of AirPilot, built from
https://github.com/0PeterAdel/airpilot at commit
`5ffbbac8083002f810307b7c39606c334cc75a03` (recorded before any change; see `AUDIT.md`).
It installs separately from AirPilot: application ID `com.balarakesh.handsoff`.

- Licence/copyright: `LICENSE` and `NOTICE` are byte-for-byte unchanged, original
  SPDX/copyright headers are kept at the top of every source file, and the About
  screen ("About HandsOff") credits AirPilot with the repo link.
- No forced update, no HandsOff account, no backend of its own.

## Changes (marked files)

Files changed in code are marked at the change site with a `HandsOff:` comment
(or are listed here). Summary:

1. **Updater removed** — deleted `update/AppUpdateManager.kt`,
   `ui/MandatoryUpdateDialog.kt`, `res/drawable/ic_menu_update.xml`,
   `res/xml/file_paths.xml`, `AppUpdateManagerTest.kt`; removed
   `REQUEST_INSTALL_PACKAGES` + FileProvider from `AndroidManifest.xml`;
   removed all update checks/gates from `MainActivity.kt`,
   `AssistLaunchActivity.kt`, `widget/WidgetStartActivity.kt`,
   `service/AgentForegroundService.kt`; removed `update_*` strings (EN+AR) and
   the FileProvider keep-rule in `app/proguard-rules.pro`. The two helpers the
   wake-word pack still needs (`sha256File`, `formatBytes`) moved into
   `wake/WakeModelManager.kt`. New `AppInfo.kt` only reads the installed
   version name for the About screen/prompt — it performs no network check.
2. **Package rebrand** — `io.airpilot.android` → `com.balarakesh.handsoff`
   (namespace, applicationId, source directories, AIDL, tests, manifest actions,
   deep-link scheme `airpilot://` → `handsoff://`, prefs/DB/channel names).
   Classes renamed: `HandsOffOrbView`, `HandsOffWidget`,
   `HandsOffNotificationListener`; widget resources `handsoff_widget.xml`;
   theme `Theme.HandsOff`. Version reset to `1.0.0` (versionCode 1).
3. **User-visible text** — app name, Accessibility service name/description,
   notifications, widget label, Quick Settings tiles, home/onboarding/menu
   strings say HandsOff (EN+AR). Default wake phrase is now **“Hey HandsOff”**
   (`WakeProfileStore.DEFAULT_PHRASE`, presets in `WakeWordSetupActivity.kt`);
   the old “Hey Pilot” default is gone.
4. **Onboarding (`ui/MainActivity.kt`)** — Welcome now explains why
   Accessibility + mic/notifications are needed; the Accessibility step keeps
   the explain-then-open-Settings flow and the restricted-settings guide, spells
   out the “Allow restricted settings” steps up front on Android 13+, asks for
   microphone then notification permission (own launchers that never start a
   capture session), and adds an obvious red “Turn off HandsOff Controls”
   button that opens Accessibility settings.
5. **About screen (new `ui/AboutActivity.kt` + `ic_menu_info.xml`)** — replaces
   the old “Check for updates” footer entry; shows the AirPilot attribution,
   repo link and version, and opens the upstream repo in the browser.
6. **Prompt identity (`agent/PromptBuilder.kt`)** — now correctly describes
   HandsOff as a personal rebrand based on Peter Adel's AirPilot.
7. **Signing env renamed** — `AIRPILOT_KEYSTORE*` → `HANDSOFF_KEYSTORE*` in
   `app/build.gradle.kts` and `.github/workflows/*.yml`; CI artifact names
   renamed to HandsOff. If you fork this to GitHub, set the new secret names.
8. **New tests** — `HandsOffRebrandTest.kt` (wake phrase, share scheme, moved
   helpers); `PromptBuilderTest.kt` expectation updated for the new identity
   wording. `AppUpdateManagerTest.kt` deleted with the updater.
9. **Audit fixes** — banking/finance/password-manager packages added to
   `input/SystemGuards.kt` blocked substrings (mirroring the notification
   filter), with hard capture gates: `ControlAccessibilityService` +
   `capture/AccessibilityScreenCapturer.kt` + `capture/ScreenCapturer.kt`
   (via `isBlocked` from `AgentForegroundService.kt`) refuse to produce/hand
   out frames and `currentRootNode()` returns null on blocked apps.
   Onboarding now also asks mic+notifications from `finishOnboarding()` when
   Accessibility was already enabled (ACCESS stage skipped). Upstream
   `HTTP-Referer` header removed from OpenRouter calls in `VisionProvider.kt`.
   Round-2 audit fixes: capturer handouts (`latestFrame`/`captureFreshFrame`
   in both capturers) are gated so no stale/pre-block frame is handed out,
   both capturers re-check immediately before storing an encoded frame,
   `isCurrentPackageBlocked()` fails closed when no foreground app can be
   identified and the `rootInActiveWindow` fallback is package-checked,
   Copilot refuses frames for safety-blocked snapshots, and well-known
   banking packages without “bank” in the package name (Chase, Wells Fargo,
   Capital One, Amex, Citi, HSBC, Barclays, Kotak) are blocked too.
   Round-3 fix: `ScreenCapturer.captureFreshFrame()` returns are all gated
   (closed/existing/awaited/fallback) so no stale pre-switch frame escapes.
10. **Wave-2 fixes (user-reported on device)** — Onboarding on Android 13+
    now shows the restricted-settings guide FIRST with numbered
    "1. Open App info" / "2. Open Accessibility" buttons. Assistant voice
    playback uses `USAGE_MEDIA` (loudspeaker) instead of
    `USAGE_VOICE_COMMUNICATION` (earpiece). Language: prompt LANGUAGE rule
    (default English) + per-reply TTS locale (Arabic text → Arabic voice,
    otherwise English/US voice), so replies follow the user's spoken
    language instead of defaulting to Arabic. No `speechConfig` is sent to
    Gemini Live: native-audio models reject/ignore an explicit language
    code, and sending one broke session setup ("Connecting…" hang).
    Tap path reverted to the original direct coordinate mapping (an
    experimental snap-to-element helper was removed as unnecessary);
    default frame edge kept at 900px for sharper model aiming.
    Turn detection: `START/END_SENSITIVITY_LOW` + 1200ms
    silence so room noises don't cut the assistant or the user off
    mid-sentence, plus playback-aware mic muting in `AudioStreamer`
    (mic closed while assistant audio plays + 250ms, so loudspeaker
    echo cannot self-interrupt; it reopens for the human voice).
    Live-connect watchdog: if Gemini never answers within
    45s the session fails with a plain-language message instead of hanging on
    "Connecting…", and `speechConfig` is omitted from the minimal retry.

OpenRouter sign-in is unchanged in mechanism (PKCE + loopback callback in
`providers/OpenRouterOAuth.kt`, now returning via `handsoff://oauth/done`);
it does not depend on the application ID. It was **not** exercised against a
real OpenRouter account (see “Not tested”).

## Logo (user-supplied artwork, 2026-12-25)

Blue gradient bubble + white cursor, generated from the supplied PNG
(bubble content fills ~68% of the adaptive canvas; the source stored both
background and cursor transparent, so the enclosed cursor was repainted white):

- Launcher icon: `res/mipmap-{mdpi..xxxhdpi}/ic_launcher_foreground.png`,
  referenced by `res/mipmap-anydpi/ic_launcher.xml` (background `@color/bg_primary`)
- Full-colour in-app logo: `res/drawable-nodpi/ic_handsoff_logo.png`
  (home-screen widget, onboarding orbit centre, restricted-settings guide, About screen)
- Monochrome tile/notification version: `res/drawable-nodpi/ic_handsoff_tile.png`
  (Quick Settings tiles + all notification small icons; system tints it)
- Deliberately unchanged: the on-screen tap cursor (`drawable/ic_cursor.xml`
  + overlay glider) — that mouse pointer stays as-is per request
- Icon background colour: `bg_primary` in `app/src/main/res/values/colors.xml`

## Signing key (HandsOff)

- Keystore: `~/work/handsoff-signing/handsoff-release.jks` on this VM
  (alias `handsoff`, RSA-2048, valid to 2054). Its password is in
  `~/work/handsoff-signing/keystore-password.txt` (mode 600) — **not committed,
  not printed in chat**. Back up BOTH files somewhere safe (e.g. your own
  encrypted storage/password manager): losing them means future HandsOff builds
  cannot be installed over this one (Android requires the same signature for
  updates), and there is no recovery.
- Certificate SHA-256 fingerprint (public, for verification):
  `1C:46:B8:12:69:40:35:30:BF:E6:3A:0E:92:AF:C1:89:40:92:AF:51:EE:93:36:73:D2:CD:5F:BF:47:A6:B2:F3`
- Build env vars: `HANDSOFF_KEYSTORE`, `HANDSOFF_KEYSTORE_PASSWORD`,
  `HANDSOFF_KEY_ALIAS`, `HANDSOFF_KEY_PASSWORD`.

## Build

No APK was built in this pass — at the final step the instruction was to fix
the code and run tests, but not to build the APK. The signed key above is
ready when you want a build. To build the release APK yourself:

```bash
cd ~/work/handsoff
export ANDROID_HOME=/home/azureuser/Android/Sdk
export HANDSOFF_KEYSTORE=~/work/handsoff-signing/handsoff-release.jks
export HANDSOFF_KEYSTORE_PASSWORD="$(cat ~/work/handsoff-signing/keystore-password.txt)"
export HANDSOFF_KEY_ALIAS=handsoff
export HANDSOFF_KEY_PASSWORD="$HANDSOFF_KEYSTORE_PASSWORD"
./gradlew --no-daemon testDebugUnitTest lintRelease assembleRelease
# APK: app/build/outputs/apk/release/app-release.apk
sha256sum app/build/outputs/apk/release/app-release.apk
adb install -r app/build/outputs/apk/release/app-release.apk
```

No API key is in the code or APK: enter your own provider key in the app on
your phone. (Note: `adb install` needs USB debugging / developer options on
the phone; no Play Protect change is required for adb installs.)

## Phone test checklist

See the delivery report for the full checklist (install, onboarding,
restricted settings, turn-off button, providers, wake phrase, safety screens).
