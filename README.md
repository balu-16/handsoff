<p align="center">
  <img src="app/src/main/res/drawable-nodpi/ic_handsoff_logo.png" width="140" alt="HandsOff logo">
</p>

<h1 align="center">HandsOff</h1>

<p align="center">
  <strong>Android voice &amp; vision agent that controls your phone — using your own AI keys.</strong><br>
  No server. No account. No subscription. No in-app updater.
</p>

<p align="center">
  <a href="https://github.com/balu-16/handsoff/actions/workflows/ci.yml"><img src="https://github.com/balu-16/handsoff/actions/workflows/ci.yml/badge.svg" alt="Android CI"></a>
  <img src="https://img.shields.io/badge/version-1.0.0-22d3ee?style=flat" alt="Version 1.0.0">
  <img src="https://img.shields.io/badge/Android-11%E2%80%9316-a1a8b3?style=flat" alt="Android 11 to 16">
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="License: Apache 2.0"></a>
</p>

> **About this project:** HandsOff is a personal rebrand built from the open-source
> [AirPilot](https://github.com/0PeterAdel/airpilot) project
> (commit `5ffbbac8083002f810307b7c39606c334cc75a03`), under the
> [Apache License 2.0](LICENSE). The original `LICENSE`/`NOTICE` and copyright
> headers are retained unchanged — see [Attribution](#attribution) below.
> The forced in-app updater from the original has been **removed**: HandsOff never
> checks for updates, never phones home, and cannot be remotely controlled.

---

## What HandsOff does

Talk to your phone and it acts: open apps, tap exact controls, type into fields,
search inside apps, read and reply to notifications, run scheduled tasks, and
answer questions about what's on screen — in English by default, switching to
your language when you speak another one.

- **Live voice + screen** (Gemini Live) or step-by-step **Smart Vision** with any supported provider
- **AI providers (bring your own key):** Google Gemini (free tier + live voice), OpenRouter (incl. 1-tap sign-in and free models), Groq, local Ollama/LM Studio, or any OpenAI-compatible endpoint
- **On-device memory, saved routines** (offline, 0 tokens), **scheduled tasks**, **event triggers** (Bluetooth/Wi-Fi/charger/notifications), **Screen HandsOff copilot** bar, **notification copilot**
- **Optional offline wake word** ("Hey HandsOff") with voiceprint — off by default, nothing listens until you enroll
- **Safety built in:** password fields, OTP/entry screens, permission dialogs, package installers, banking and password-manager apps are blocked from automation; risky actions (send/delete/pay) ask for confirmation

## Privacy — where your data goes

- **No backend, no database server.** Everything runs on your phone: local SQLite
  databases for memory/routines/schedules/triggers, settings in private storage,
  and API keys encrypted with AES-256-GCM in the Android KeyStore
- **No analytics, ads, crash reporting, or tracking.** No Firebase.
- The only network destinations are the AI provider **you** configure
  (your key, your choice), searches you ask for, and — only if you enable the
  wake word — a one-time ~4.5 MB model download (SHA-256 verified)
- Notifications are kept in RAM only. Uninstalling HandsOff deletes its data

## Quick start

**Requirements:** Android 11 or newer.

1. **Install the APK** (build it yourself — see [Build](#build-from-source)):
   ```bash
   adb install -r app/build/outputs/apk/release/app-release.apk
   ```
   (Installing via ADB avoids browser sideload warnings. HandsOff installs
   separately from AirPilot: package `com.balarakesh.handsoff`.)
2. **Connect an AI provider:** open HandsOff → *Get started* → sign in with
   OpenRouter, or paste a free Gemini/Groq key, or point it at your local
   Ollama server. Models are fetched and picked automatically.
3. **Allow Accessibility** (required for phone control). On Android 13+,
   sideloaded apps are blocked from Accessibility until you allow it:
   1. **App info → ⋮ → Allow restricted settings** (the app's onboarding
      walks you through this with an animated guide)
   2. **Accessibility → Installed apps → HandsOff Controls → On**
   3. Allow **microphone** and **notifications** when asked
4. Tap the orb **Start** and speak.

> Tip (Xiaomi/HyperOS): set battery to *No restrictions*, enable *Autostart*,
> and lock HandsOff in Recents so the system doesn't stop Controls.

## Build from source

**You need:** JDK 17+ (CI uses 21), Android SDK platform 37 + build-tools 36.
No server, database, or account is required to build.

```bash
git clone https://github.com/balu-16/handsoff.git
cd handsoff
printf 'sdk.dir=/path/to/Android/Sdk\n' > local.properties

# Debug APK (quickest way to try it):
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# Full check + signed release build (143 unit tests + lint + R8):
./gradlew testDebugUnitTest lintRelease assembleRelease
```

### Signing releases

Release signing reads environment variables only — **never commit a keystore**:

```bash
keytool -genkeypair -v -keystore handsoff-release.jks -alias handsoff \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -dname "CN=Your Name, O=HandsOff, C=IN"

export HANDSOFF_KEYSTORE=$PWD/handsoff-release.jks
export HANDSOFF_KEYSTORE_PASSWORD=...   # your choice — back it up somewhere safe
export HANDSOFF_KEY_ALIAS=handsoff
export HANDSOFF_KEY_PASSWORD=...
./gradlew assembleRelease
```

Without these variables, `assembleRelease` produces an unsigned APK.
**Back up your keystore and passwords:** Android only installs updates over an
existing install if the signing key matches, and there is no recovery if lost.

GitHub Actions (`.github/workflows/`) builds and lints on every push, and can
publish a signed draft release from a version tag when the four
`HANDSOFF_KEYSTORE_*` / `HANDSOFF_KEY_*` repository secrets are set.

## Project notes

- [`AUDIT.md`](AUDIT.md) — pre-change security audit of the original code
  (permissions, endpoints, data flows, findings ranked by severity)
- [`HANDSOFF.md`](HANDSOFF.md) — what was changed for HandsOff and why
- [`docs/providers-guide.md`](docs/providers-guide.md) — provider setup details

## Attribution

HandsOff is a derivative work based on [AirPilot](https://github.com/0PeterAdel/airpilot)
by Peter Adel and contributors, licensed under the
[Apache License, Version 2.0](LICENSE) (`SPDX-License-Identifier: Apache-2.0`).
The `NOTICE` file and per-file copyright headers are retained as required.
The Apache license covers the source code only — it does not grant rights to
the AirPilot name or trademarks. HandsOff's logo and branding are its own.

HandsOff is an independent project and is not affiliated with Google,
OpenAI, OpenRouter, or Groq.
