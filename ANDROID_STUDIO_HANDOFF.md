# CalcVault — Android Studio Handoff

> **Purpose:** everything an agent (Gemini in Android Studio) or a human needs to take this repo
> from "builds" to "shipped". Verified on CI, not assumed.

| Item | Value |
|---|---|
| Repo | `Enigmaticzain/calcvault` |
| Branch to work on | `arena/286bab8b-calcvault` (PR #1 → `main`) |
| Android module | `:app` (`com.calcvault`), 196 Kotlin files |
| Toolchain | AGP 8.13.2 · Gradle 8.13 · Kotlin 1.9.22 · compileSdk 34 · buildTools 34.0.0 · minSdk 26 · targetSdk 34 · JDK 17 |

## 0. Verified status (GitHub Actions, pipeline `Build and Test`)

| Job | Result | Notes |
|---|---|---|
| Lint Code (`:app:ktlintCheck`) | ✅ pass | baseline wired in `app/build.gradle` |
| Build APK (`:app:assembleDebug`) | ✅ pass | `Calculator-debug-1.1.apk` |
| Build Release APK (`:app:assembleRelease`) | ✅ pass | R8 minify + resource shrink, **unsigned** |
| Unit Tests (`:app:testDebugUnitTest`) | ✅ pass | 6 test classes |
| Feature Integration Audit | ✅ pass | `scripts/verify_feature_integration.py` |
| Build Companion Debian Package | ✅ pass | `calcvault-companion_1.0.0_amd64.deb` |

The whole pipeline was red for the repo's entire history before this branch. Everything below
that used to be listed as "suspected blocker" was **wrong** — the Kotlin code compiles cleanly.

### What was actually broken (now fixed)
1. `AndroidManifest.xml` had legacy `package="com.calcvault"` → removed (AGP 8 rejects it).
2. `gradle.properties` hardcoded `org.gradle.java.home=/usr/lib/jvm/java-17-openjdk-amd64` →
   removed; breaks any machine/runner with a different JDK path.
3. `app/config/ktlint/baseline.xml` existed but was never referenced → wired into `ktlint {}`,
   so the lint gate only fails on *new* violations.
4. CI used `android-actions/setup-android@v3`, which fails on current runner images → dropped;
   the ubuntu image already ships platforms 34/35/36 + build-tools 34.0.0.
5. CI never set `sdk.dir`, and AGP did not pick the SDK up from the environment →
   `echo "sdk.dir=$ANDROID_HOME" > local.properties` before every Gradle invocation.
6. ProGuard config could not survive R8: `-flattenpackagehierarchy` conflicted with
   `-repackageclasses`, Ktor's `IntellijIdeaDebugDetector` references JVM-only
   `java.lang.management.*`, and reflection-heavy libraries had no keep rules. Added
   `-ignorewarnings`, `-dontwarn` for JVM-only packages, and keep rules for
   Gson / Room / SQLCipher / libsignal / Glide / ZXing.

---

## 1. Copy-paste prompt for Android Studio

Paste into the Gemini/Agent panel after opening the project on branch `arena/286bab8b-calcvault`:

```text
You are the release engineer for the CalcVault Android app (repo: Enigmaticzain/calcvault,
branch: arena/286bab8b-calcvault, PR #1). Read ANDROID_STUDIO_HANDOFF.md at the repo root first —
it lists what is already verified. Do not re-litigate the build setup: the debug APK, the R8
release APK, the unit tests and ktlint ALL pass on CI today.

Goal: take CalcVault from "builds green" to "installable, shippable release".

Work in this order, one commit per item, and stop to report after each:

1. SIGNING. There is no signingConfig, so release APKs are unsigned. Add a release
   signingConfig that reads storeFile/storePassword/keyAlias/keyPassword from
   ~/.gradle/gradle.properties or environment variables, fails loudly if missing, and never
   commits the keystore (*.jks/*.keystore are git-ignored). Verify `./gradlew :app:assembleRelease`
   then produces a signed APK, and add `:app:bundleRelease` for Play (AAB).

2. SDK LEVELS. targetSdk 34 blocks new Play submissions (API 35+ required, 36 by now).
   Bump compileSdk/targetSdk to 35 (and buildTools to 35.0.0), fix every resulting
   behavior change — edge-to-edge insets, POST_NOTIFICATIONS flow, foreground-service types
   (dataSync/microphone/camera), exact alarms, boot receiver — and re-run the full CI pipeline.
   Do not bump to 36 in the same commit; keep the diff reviewable.

3. STORAGE POLICY. The manifest requests MANAGE_EXTERNAL_STORAGE, which will get a calculator
   app rejected on Play. Audit com.calcvault.storage and com.calcvault.ui.vault, migrate to
   app-scoped storage / MediaStore / SAF, then drop the permission and
   android:requestLegacyExternalStorage. If a "USB vault export" feature genuinely needs
   broad access, isolate it behind a separate product flavor that is not published to Play.
   Also check org.signal:libsignal-client vs org.signal:libsignal-android for the Android target.

4. RELEASE RUNTIME SMOKE TEST. The minified+obfuscated build has never been run. Install
   Calculator-release-1.1.apk on a real device/emulator and exercise: first-run setup,
   passphrase unlock, calculator, chat, call screen, media/vault file import, notes, sync
   service. Anything that breaks is a missing keep rule — add it to app/proguard-rules.pro,
   do not disable minification.

5. DEVICE-LEVEL FUNCTIONAL PASS. No instrumented tests exist (app/src/androidTest is missing
   while androidTestImplementation deps are declared). Add a handful of Espresso smoke tests for
   the unlock → vault → chat flow so this is regression-proof.

Rules:
- Never delete or stub a feature to make a build pass. Fix root causes and explain them.
- Do not re-add package="com.calcvault" to AndroidManifest.xml (namespace lives in build.gradle).
- Do not hardcode org.gradle.java.home; JDK 17 comes from JAVA_HOME.
- disabled_sources/ is archive-only and duplicates live code — never copy files back from it.
  app/src/main/AndroidManifest_ENABLED.xml is a stale unused duplicate; delete it.
- Do not touch companion/ (desktop .deb, already shipping) or src/ (React/AI-Studio app).
- Keep `./gradlew :app:ktlintCheck` green; fix new violations in code, never by regenerating
  app/config/ktlint/baseline.xml.

Report per step: files changed, root cause, verification command + result, and anything you
could not verify without a device.
```

---

## 2. Local setup

```bash
java -version                      # 17.x
echo $ANDROID_HOME                 # e.g. $HOME/Android/Sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties   # not committed
```

Install "Android SDK Platform 34", "Build-Tools 34.0.0", "Platform-Tools", "Command-line Tools".
(`build_calcvault.sh` automates this on Linux.)

```bash
./gradlew :app:assembleDebug        # → app/build/outputs/apk/debug/Calculator-debug-1.1.apk
./gradlew :app:assembleRelease      # → app/build/outputs/apk/release/Calculator-release-1.1.apk (unsigned)
./gradlew :app:testDebugUnitTest
./gradlew :app:ktlintCheck
```

---

## 3. Release-readiness backlog (owner: Android Studio agent)

| Priority | Item | Why it blocks shipping |
|---|---|---|
| P0 | Signing config + `bundleRelease` | Play rejects unsigned artifacts |
| P0 | `targetSdk` 34 → 35/36 | Play Console rejects new submissions below the current API level |
| P0 | Run the minified release build on a device | R8 has never executed this app; missing keep rules crash at runtime only |
| P1 | `MANAGE_EXTERNAL_STORAGE` removal | Policy rejection risk for a calculator app |
| P1 | `org.signal:libsignal-client` → `libsignal-android` | Client artifact ships desktop JNI libs, not Android `.so` |
| P2 | Instrumented tests (`app/src/androidTest`) | Zero automated coverage of UI flows |
| P2 | Deprecated API cleanup | `startActivityForResult`, `getParcelableExtra`, `VIBRATOR_SERVICE`, `overridePendingTransition`, `FLAG_FULLSCREEN`, `setAudioStreamType` (~40 warnings) |
| P2 | Delete `AndroidManifest_ENABLED.xml`, resolve `disabled_sources/` | Stale duplicates that invite duplicate-class errors |
| P3 | `versionCode`/`versionName` (`2` / `1.1`) | Bump deliberately per release |

---

## 4. Desktop companion (do not break)

`companion/` builds `calcvault-companion_1.0.0_amd64.deb` on CI and passes
`node tests/run-validation.js` (pairing, backup/restore, upload/download, leakage checks).
Only Linux deb is configured (no `win`/`mac` target, no icons); packaging is CI-tested but the
Electron window is never smoke-tested.

## 5. CI

`.github/workflows/build-and-test.yml` — triggers on push/PR to `main`/`develop`:
`lint` → (`build`, `build-release`, `unit-tests`) + `companion-deb` → `integration-tests` →
`result` (fails the run if any of those fail). Sonar is optional and non-blocking.
