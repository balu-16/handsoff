<!--
SPDX-License-Identifier: Apache-2.0
Copyright 2026 Peter Adel / AirPilot Contributors
https://github.com/0PeterAdel/airpilot
HandsOff note: pre-change audit written before any code/build changes, at the commit below.
-->

# HandsOff — pre-change audit of AirPilot source

- Source repo (exact, not a fork): https://github.com/0PeterAdel/airpilot
- Starting commit: `5ffbbac8083002f810307b7c39606c334cc75a03` ("docs: v1.5.0 fastlane store metadata, Arabic listing, PNG assets & privacy policy (#67)", 2026-12-24)
- Audited before running any build script contents beyond reading them: `gradlew`/`gradlew.bat` reviewed as stock Gradle wrapper scripts (wrapper jar committed, `distributionSha256Sum` pinned in `gradle/wrapper/gradle-wrapper.properties`).
- Baseline verified: `./gradlew --no-daemon testDebugUnitTest lintDebug` on JDK 17 / Android SDK 37 → **BUILD SUCCESSFUL, 145 unit tests, 0 failures, 0 errors**; lint warnings only (no errors).
- **Stop condition check: NOT triggered.** No undocumented exfiltration endpoint was found. Every network destination below is either (a) the user-chosen AI provider (the app's core, documented function), (b) the documented GitHub update check/download, (c) the documented, SHA-256-pinned wake-model download, or (d) a browser intent the user taps. Removal of (b) is Step 2 regardless.

## Findings, ranked by severity

### HIGH — forced in-app updater can download and install a replacement APK
- `app/src/main/java/io/airpilot/android/update/AppUpdateManager.kt:136-195` — `checkForUpdate()` GETs `https://api.github.com/repos/0PeterAdel/airpilot/releases/latest` (line 237) with `User-Agent: AirPilot-Android/<version>` (line 156); a newer stable release is persisted (`savePendingUpdate`, line 192) so going offline cannot bypass it (lines 54-58 comment + `loadPendingUpdate`).
- `app/src/main/java/io/airpilot/android/ui/MandatoryUpdateDialog.kt:284-373` — downloads the APK, verifies SHA-256, then launches the package installer via FileProvider (`application/vnd.android.package-archive`, line 360). Non-dismissible blocking dialog.
- `app/src/main/java/io/airpilot/android/ui/MainActivity.kt:241-281,354-398,887,1155-1157` — checked on launch/resume, from the menu ("Check for updates" → forces dialog at 354-360), and gates other entry points (`AssistLaunchActivity.kt:51`, `widget/WidgetStartActivity.kt:39`, `service/AgentForegroundService.kt:207`).
- `app/src/main/AndroidManifest.xml:15` — `REQUEST_INSTALL_PACKAGES`; `app/src/main/res/xml/file_paths.xml:3` — FileProvider exposes only `cache/updates/`; used only by this installer (`MandatoryUpdateDialog.kt:354-356`).
- Mitigations present upstream: HTTPS-only host allowlist `github.com`/`*.githubusercontent.com` incl. redirect re-validation (AppUpdateManager.kt:306-316, 489-491), SHA-256 from release digest/`SHA256SUMS` compared before install (519-524). Residual risk: **no signature check beyond SHA-256 hosted on the same GitHub release**, and if `sha256` is blank the only check is `downloaded >= 100 KiB` (525-528, `MIN_UNVERIFIED_APK_BYTES`). Anyone controlling that repo/release can push an "update" the app presents as mandatory. → Removed entirely in Step 2.

### HIGH — Accessibility service can read screen content, take screenshots, and perform gestures; screenshots/audio go to the chosen provider
- `app/src/main/res/xml/accessibility.xml:2-7` and `xml-v33/accessibility.xml` — `canRetrieveWindowContent`, `canPerformGestures`, `canTakeScreenshot`, events incl. window/content changed, clicked, scrolled, text changed/focused/selection, touch interaction. v33 adds `flagInputMethodEditor`.
- `app/src/main/java/io/airpilot/android/service/ControlAccessibilityService.kt` — dispatches taps/swipes/text, tracks the active window.
- Data sent onward (core function, by design): UI-tree text + JPEG screenshots inside prompts to the configured provider (`providers/VisionProvider.kt:171-207,381-393`; `agent/PromptBuilder.kt`, `agent/AgentOrchestrator.kt`), and in Gemini Live mode 16 kHz mic PCM + ≤1 fps JPEG frames over `wss://generativelanguage.googleapis.com/...BidiGenerateContent` (`providers/GeminiLiveTransport.kt:74-79,183-200`). Password/sensitive nodes are skipped (`accessibility/UiTreeExtractor.kt:85-86`, `copilot/CopilotScreenReader.kt:124`), but a screenshot of a non-password screen (e.g. a banking balance screen) *is* sent if a session is run there — see MEDIUM below.

### MEDIUM — banking-app exclusion is partial, not a hard block on capture/control
- `app/src/main/java/io/airpilot/android/input/SystemGuards.kt:22-59` — `isBlockedPackage` blocks permission-controller, package installers, `systemui`, keyguard, `com.google.android.gms.auth`, VPN dialogs, biometrics settings, and packages containing `credential|biometric|lockscreen|pinentry|keyguard`. **Banking apps are not in this list.**
- `app/src/main/java/io/airpilot/android/notifications/NotificationModels.kt:34-68` — notification privacy filter *does* drop packages containing `bank|wallet|paypal|instapay|vodafonecash|fawry|authenticator|1password|bitwarden|keepass|lastpass|dashlane|stripe|wise|revolut|binance|coinbase`, its own packages, blocked system packages, and OTP-like text (keyword + 4–8 digit code). This covers notifications only.
- Password/OTP handling that does exist: password input types rejected (`SystemGuards.kt:16-20,44-52`; `input/SafeTextEditor.kt:87`), password nodes skipped in UI-tree/copilot reads, risky credential words require confirmation (`safety/OnDeviceSafetyGate.kt:31,93-96`).
- Net effect verified by reading + existing tests (`SafetyGateTest`, `NotificationAndTriggerTest`, `ScreenCopilotTest` pass): password fields, installers, permission dialogs and OTP *notifications* are kept out; a banking app's regular (non-password) screen is not hard-blocked from screenshot/UI-tree capture during a user-started session. Unchanged in HandsOff except rebrand (Step 4 asks to keep existing exclusions; hardening beyond that is noted as a follow-up, not silently claimed).

### MEDIUM — cleartext HTTP permitted app-wide by network config
- `app/src/main/res/xml/network_security_config.xml:4` — `<base-config cleartextTrafficPermitted="true">` with system trust anchors (lint `InsecureBaseConfiguration`). Intended for LAN Ollama/LM Studio.
- Code-side guard: `providers/ProviderConfig.kt:127-149` — `validateBaseUrl` allows `http://` only for localhost/private-LAN hosts (incl. `100.*` CGNAT/Tailscale, `*.local`), rejects embedded credentials; cloud providers are https defaults (`ProviderConfig.kt:37,45,53`). Residual risk: any *https* URL the user types into the custom-provider field receives the API key (`Authorization: Bearer …`, VisionProvider.kt:385,432) — by-design BYO-gateway behaviour, but worth knowing.

### MEDIUM — wake-word model pack downloads executables-adjacent binaries at runtime
- `app/src/main/java/io/airpilot/android/wake/WakeModelManager.kt:39-65` — on demand, downloads 3 ONNX files (~4.5 MB total) from `raw.githubusercontent.com/snakers4/silero-vad` and `github.com/dscripka/openWakeWord` releases; host allowlist + redirect re-check (89-97, 148-150), per-file pinned SHA-256 + exact size verified before use (42-64, 168-177), stored only under `filesDir/wake_models/` (70). Sends only a GET with `User-Agent: AirPilot-Android` (136). This is documented in-app ("Download pack (SHA-256 verified)"), but it is a runtime download independent of the APK — kept in HandsOff, flagged here.

### LOW — exported components and deep links
- `AndroidManifest.xml:51-66` — MainActivity exported with `airpilot://oauth` and `airpilot://routine` VIEW/BROWSABLE filters. Routine import exists for shared `.airpilot` links; Routines UI warns to review steps (`res/values/strings.xml:410`). OAuth callback mainly uses the loopback listener (below); the deep-link fallback returns to the app.
- Exported but permission-bound: Accessibility (`BIND_ACCESSIBILITY_SERVICE`, manifest:219), NotificationListener (`BIND_NOTIFICATION_LISTENER_SERVICE`, 232), QS tiles (`BIND_QUICK_SETTINGS_TILE`, 141/155), `rikka.shizuku.ShizukuProvider` exported=true with `INTERACT_ACROSS_USERS_FULL` (248-254) — Shizuku's standard provider declaration; inert unless the separate Shizuku app is running.
- `AssistLaunchActivity` exported for `ACTION_ASSIST` (111-122) — any app can invoke the assistant gesture entry; it only routes into the app's own flows.

### LOW — other security-relevant configuration
- API keys: `providers/KeyVault.kt:26-64` — AES-256-GCM, key in AndroidKeyStore (alias `airpilot.vault.key`), IV prepended, ciphertext in MODE_PRIVATE SharedPreferences; errors redact the key (`VisionProvider.kt:496-499`). `allowBackup=false`, cloud backup + device transfer exclude sharedpref (`AndroidManifest.xml:41-43`, `res/xml/backup.xml`). Provider name/model/base-URL are plaintext prefs (non-secret). **No hardcoded real API keys/secrets found** — only test fakes (`app/src/test/.../ProviderConfigTest.kt:63-64` `"AIzaSyAbcdef1234567890"`, `ModelLatencyAndSpeedProfileTest.kt:145` `"test-key"`). CI also scans tracked files for key patterns (`.github/workflows/ci.yml` repo-hygiene job).
- OpenRouter sign-in: `providers/OpenRouterOAuth.kt:49-145` — PKCE S256, one-shot loopback `http://127.0.0.1:<port>/airpilot/oauth/<nonce>` listener bound to loopback only (71), code exchanged at `POST https://openrouter.ai/api/v1/auth/keys` (125-135); returned key goes straight to KeyVault. No client secret, no backend.
- Optional self-heal surface: `WRITE_SECURE_SETTINGS` (manifest:19-21, signature-level, only effective if granted via ADB) used by `accessibility/SecureSettingsRebinder.kt`; Shizuku rebinder (`accessibility/ShizukuRebinder.kt`, `ShizukuRebinderUserService.kt`) can re-enable the accessibility service via the separate Shizuku app when the user opts in. Both off by default (`KeyVault.kt:101` `shizukuSelfHeal=false`).
- Scheduled tasks use exact alarms (`SCHEDULE_EXACT_ALARM`, manifest:13); boot/package receiver restarts configured schedules/keep-alive (`service/BootAndPackageReceiver.kt`).

### LOW — tracking / telemetry audit result
- No analytics, ads, crash-reporting, or fingerprinting SDKs in dependencies (`app/build.gradle.kts` — only AndroidX activity/core, coroutines, OkHttp, Shizuku api/provider, ONNX Runtime) and no `Log.` call sends data off-device (38 log sites, on-device only). No Firebase/Google-services wiring.
- Data sent to the *user-chosen* provider includes: prompts (incl. memory block if enabled), UI-tree text with password nodes removed, JPEG screenshots, and — Gemini Live only — mic audio + frames. Model-catalog calls send the key header + GET `/models` to the configured base (`providers/ModelCatalog.kt:48-82`). OpenAI-compatible calls to OpenRouter add `HTTP-Referer: https://github.com/0PeterAdel/airpilot` and `X-Title: AirPilot Android` (`VisionProvider.kt:388-389,435-436`) — identifies the client to OpenRouter, no user data.
- Local storage: Room/SQLite databases for memory, routines, schedules, triggers (`memory/`, `routines/`, `scheduler/`, `triggers/` packages); notifications kept in RAM only (ring buffer, max 30). Installed-app list is read on-device to launch apps / build prompts (`agent/AppLauncher.kt:277-293`) — app labels/package names can therefore appear in the prompt sent to the chosen provider.

## Permissions (manifest) and why

| Permission | Used by |
|---|---|
| INTERNET, ACCESS_NETWORK_STATE | Provider calls, wake-model download (update check removed in HandsOff) |
| RECORD_AUDIO | Voice sessions, wake word, dictation |
| POST_NOTIFICATIONS | Foreground-service / session notifications |
| FOREGROUND_SERVICE + MEDIA_PROJECTION/MICROPHONE/SPECIAL_USE variants | Agent, keep-alive, wake-word services (manifest:161-185) |
| RECEIVE_BOOT_COMPLETED, WAKE_LOCK | Resume schedules/wake after reboot; keep CPU awake during sessions |
| SET_ALARM / SCHEDULE_EXACT_ALARM | Scheduled tasks |
| REQUEST_INSTALL_PACKAGES | **Updater only → removed** |
| REQUEST_IGNORE_BATTERY_OPTIMIZATIONS | Keep-alive guidance (Play-policy-sensitive; no Play submission targeted) |
| BLUETOOTH_CONNECT | Bluetooth event triggers |
| WRITE_SECURE_SETTINGS | Optional ADB-granted accessibility self-heal |
| Notification-listener + Accessibility bindings | Notification copilot/triggers; ControlAccessibilityService |

Launcher `<queries>` (manifest:23-38) expose MAIN/LAUNCHER/ALL_APPS and speech-recognition intents for app launching/voice input features.

## Network endpoints (code)

- Gemini REST `https://generativelanguage.googleapis.com/v1beta` — `POST /models/{model}:generateContent` (key header `x-goog-api-key`), `GET /models` — prompt + optional JPEG screenshot. (VisionProvider.kt:171,284; ModelCatalog.kt:51-52)
- Gemini Live `wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent` — mic PCM, JPEG frames, tool calls. (GeminiLiveTransport.kt:74-79)
- OpenRouter `https://openrouter.ai/api/v1` — `POST /chat/completions` (Bearer key, `HTTP-Referer`/`X-Title`), `GET /models`, OAuth `GET /auth?...` in browser + `POST /api/v1/auth/keys` (code+verifier → key). (VisionProvider.kt:382-389; OpenRouterOAuth.kt:125-135)
- Groq `https://api.groq.com/openai/v1` — same chat-completions shape. (ProviderConfig.kt:53)
- User-configured Ollama/LM-Studio/custom base URL (default examples `http://192.168.1.100:11434/v1`, `http://127.0.0.1:1234/v1`) — same shape; http only for private/loopback hosts.
- GitHub: update check `api.github.com/.../releases/latest` + APK download (removed in HandsOff); wake models from `raw.githubusercontent.com`/`github.com` with pinned SHA-256 (kept, user-triggered).
- Browser intents opened on user action: Google/YouTube search, arbitrary `https://` URLs from `open_url`, key-vendor pages (`aistudio.google.com/apikey`, `openrouter.ai/keys`, `console.groq.com/keys` — ProviderSettingsActivity.kt:937-939).

## Build scripts / CI reviewed before running

- `build.gradle.kts` (root): AGP 9.4.1 + Kotlin 2.5.0 from google()/mavenCentral(). `settings.gradle.kts`: FAIL_ON_PROJECT_REPOS. `gradle-wrapper.properties`: Gradle 9.9.4, pinned `distributionSha256Sum`, `validateDistributionUrl=true`.
- `app/build.gradle.kts`: compileSdk 37, targetSdk 36, minSdk 30, Java 17; release signing only from env vars `AIRPILOT_KEYSTORE*` (no keystore committed; `.gitignore` covers `*.keystore/*.jks/*.p12/*.apk`); R8+shrink on release; ABI filter arm64-v8a + armeabi-v7a; deps listed above with pinned versions.
- `.github/workflows/ci.yml`: JDK 21, `testDebugUnitTest lintDebug assembleDebug`, secret scan; `release.yml`: tag-triggered, optional base64 keystore secret, otherwise debug-signed, draft GitHub release. No other download/execution steps found. `pages.yml` publishes the static website only.

## Baseline test/lint result (pre-change)

`testDebugUnitTest lintDebug` — BUILD SUCCESSFUL in 4m21s on JDK 17; 145 tests pass. Lint: warnings only (InlinedApi vs minSdk 30, OldTargetApi (target 36 vs compile 37), BatteryLife policy warning, `InsecureBaseConfiguration`, unused resources/strings, newer-dependency notices, `StaticFieldLeak` hints). Full list in `app/build/reports/lint-results-debug.xml` (build output, not committed).

## What could not be verified

- On-device behaviour: accessibility enable flow, restricted-settings toggle, screenshot/frame capture, wake-word matching with a real voice + downloaded ONNX models, Gemini Live audio, notification-listener binding, OEM battery killers. No physical phone/emulator with Google services was used in this audit; unit tests cover the pure-Kotlin logic (parsers, safety gates, filters, OAuth callback parsing, update parsing).
- Third-party binary trust: ONNX Runtime AAR, Shizuku, and the downloadable ONNX models were checksum/format-reviewed at the code level only; their binaries were not independently reproduced or signature-verified beyond the pinned SHA-256 values in `WakeModelManager`.
- Provider-side retention: what Google/OpenRouter/Groq/a user-configured server do with prompts, screenshots and audio is governed by those services' terms, not by this code; the app cannot verify it.
- Arabic strings were reviewed for keys/coverage, not professionally translated.
- The committed Gradle wrapper jar was not decompiled; trust rests on the pinned distribution hash + stock wrapper scripts.
