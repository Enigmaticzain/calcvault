# CalcVault — Android Studio Handoff

> **Purpose:** everything an agent (Gemini in Android Studio) or a human needs to finish the
> Android build. This file is the source of truth for "where the build stands".

| Item | Value |
|---|---|
| Repo | `Enigmaticzain/calcvault` |
| Branch to work on | `arena/286bab8b-calcvault` (base: `main` @ `068e2fb`) |
| Latest build-hygiene commit | `f98ce2c` — "fix(build): clear Android build blockers" |
| Android module | `:app` (`com.calcvault`) |
| Status | Desktop `.deb` **builds and is CI-verified**. Android **has never produced an APK**. |

---

## 1. Copy-paste prompt for Android Studio

Paste this into the Gemini/Agent panel in Android Studio after opening the project on the
`arena/286bab8b-calcvault` branch:

```text
You are the build-fix agent for the CalcVault Android app (repo: Enigmaticzain/calcvault,
branch: arena/286bab8b-calcvault). Start by reading ANDROID_STUDIO_HANDOFF.md at the repo root —
it contains the full current state. Do not re-derive it, and do not rewrite the architecture.

Goal: make `./gradlew :app:assembleDebug` succeed and produce app/build/outputs/apk/debug/.

Rules:
1. CI has never run assembleDebug, so treat every compile error as new/unexpected. Fix root
   causes, don't stub features out. Never delete a feature to make the build pass — if a file
   can't compile, fix it and explain why.
2. Do not re-add `package="com.calcvault"` to app/src/main/AndroidManifest.xml (AGP 8 rejects
   it; `namespace` in app/build.gradle is authoritative).
3. Do not hardcode `org.gradle.java.home` in gradle.properties. JDK 17 via JAVA_HOME only.
4. `disabled_sources/` is NOT compiled, and every class in it already has a live copy under
   app/src/main/java. Never copy a file back from disabled_sources — it causes duplicate-class
   errors. app/src/main/AndroidManifest_ENABLED.xml is a stale duplicate; ignore it.
5. Keep the toolchain as-is first (AGP 8.13.2, Gradle 8.13, Kotlin 1.9.22, compileSdk 34,
   buildTools 34.0.0, JDK 17). Only change a version if that version is the proven cause, and
   say which alternative you chose and why.
6. Do not touch the desktop companion (companion/) or the React/AI-Studio app in src/.

Definition of done:
a. `./gradlew :app:assembleDebug` → BUILD SUCCESSFUL, APK produced.
b. `./gradlew :app:testDebugUnitTest` → the 6 test classes in app/src/test/java pass
   (ChatMessageTest, CompanionSessionCryptoTest, DoubleRatchetTest, E2EKeyManagerTest,
   X3DHTest, MultiDeviceSyncEngineTest). Fix production code, not assertions, unless an
   assertion is demonstrably wrong.
c. `./gradlew :app:ktlintCheck` → no failures. app/config/ktlint/baseline.xml already absorbs
   existing style debt; fix new violations in code instead of regenerating the baseline.
d. Report back: list of files changed, root cause per compile error, remaining warnings,
   and the exact APK path + size.

After (a)-(c) are green, do the release-readiness pass in section 4 of the handoff doc
(targetSdk bump, signing config, MANAGE_EXTERNAL_STORAGE, libsignal artifact) as a separate,
reviewable set of changes — do not mix it into the compile fixes.
```

---

## 2. Environment (must be JDK 17 + SDK 34)

```bash
java -version        # must be 17.x
echo $ANDROID_HOME   # e.g. $HOME/Android/Sdk
```

`local.properties` (not committed):

```properties
sdk.dir=/home/<you>/Android/Sdk
```

If the SDK is missing: install "Android SDK Platform 34", "Android SDK Build-Tools 34.0.0",
"Android SDK Platform-Tools", "Android SDK Command-line Tools". `build_calcvault.sh` at the repo
root automates this on Linux.

Build:

```bash
./gradlew :app:assembleDebug          # debug APK
./gradlew :app:testDebugUnitTest      # unit tests
./gradlew :app:ktlintCheck            # style gate (CI blocks on this)
./gradlew :app:assembleRelease        # unsigned release APK (no signing config yet)
./gradlew :app:bundleRelease          # AAB, still unsigned
```

APK output: `app/build/outputs/apk/debug/Calculator-debug-1.1.apk`
(output file name is set in `app/build.gradle`).

---

## 3. What is already verified / already fixed

**Verified working — desktop (`companion/`)**
- CI job `Build Companion Debian Package`: green (`npm run build:deb` → `calcvault-companion_1.0.0_amd64.deb`).
- Local: `npm install` clean, `node tests/run-validation.js` passes (pairing, backup/restore,
  upload/download, leakage checks).
- Do not modify `companion/` while fixing Android.

**Verified working — Kotlin project structure** (static audit, no compiler available on the
machine that produced this doc):
- 196 Kotlin files under `app/src/main/java`; all 36 manifest components resolve to real classes.
- No duplicate top-level classes; no references to `disabled_sources`-only symbols.
- Every third-party import has a matching Gradle dependency; no Compose usage (project is Views/ViewBinding).
- `python3 scripts/verify_feature_integration.py` → passes.

**Fixed in `f98ce2c`** (each of these would have blocked the build or the CI gate):
1. `app/src/main/AndroidManifest.xml` — removed legacy `package="com.calcvault"` (hard error on AGP 8.x).
2. `gradle.properties` — removed hardcoded `org.gradle.java.home` / `org.gradle.java.installations.locations`
   (broke Windows/macOS and any CI runner whose JDK path differs).
3. `app/build.gradle` — wired the existing `app/config/ktlint/baseline.xml` into the `ktlint {}`
   block, so `ktlintCheck` only fails on *new* violations.
4. `.github/workflows/build-and-test.yml` — `chmod +x gradlew` in the lint job; Sonar step is
   `continue-on-error` (it has no `SONAR_TOKEN`, and it is not a gate).

---

## 4. Open work, in priority order

### P0 — get the APK to compile (the actual blocker)
No CI run has ever reached `assembleDebug`; the `lint` job has failed on all 6 recorded runs and
`Build APK` + `Unit Tests` are skipped because of `needs: lint`.

Highest-suspicion items, in order:
1. **Toolchain mismatch.** AGP **8.13.2** + Kotlin **1.9.22** + `compileSdk 34` + `buildToolsVersion "34.0.0"`
   is an unusual combination (AGP 8.13 normally pairs with compileSdk 35/36, build-tools 35+, Kotlin 2.x).
   If Gradle fails during configuration rather than compilation, try, in this order:
   - drop `buildToolsVersion` (let AGP pick),
   - bump `compileSdk`/`targetSdk` to 35 and install Platform 35 + Build-Tools 35.0.0,
   - then consider AGP 8.7.x (matches compileSdk 34) or Kotlin 2.0+.
2. **`kapt` + Room** (`androidx.room:room-compiler:2.6.1`) — KAPT errors surface as odd Kotlin
   errors. If annotation processing fails, prefer KSP or align Room/Kotlin versions.
3. **Native-heavy deps** — `io.getstream:stream-webrtc-android:1.1.1`,
   `org.signal:libsignal-client:0.32.1`, `net.zetetic:android-database-sqlcipher:4.5.4`,
   `io.github.sceneview:sceneview:2.0.3`. Verify `libsignal-client` resolves for Android; the
   Android artifact is `org.signal:libsignal-android`. Check `packagingOptions` if native
   `.so` files collide.
4. Real Kotlin compile errors in the 196 source files (they have never been compiled together).

### P1 — release readiness (separate commit)
- **`targetSdk 34` blocks Play submission** (new apps need API 35+, 36 by late 2026). Bump
  `compileSdk`/`targetSdk`, then re-test foreground services, notification permission
  (`POST_NOTIFICATIONS`), exact-alarm/boot behaviour and edge-to-edge.
- **No signing config.** `release` builds are unsigned. Add a `signingConfigs` block reading a
  keystore from `~/.gradle/gradle.properties` or env vars — never commit the keystore
  (`*.jks`/`*.keystore` are already git-ignored).
- **`MANAGE_EXTERNAL_STORAGE`** in the manifest is a Play policy landmine for a calculator app.
  Audit `app/src/main/java/com/calcvault/storage/` and migrate to app-scoped storage /
  MediaStore / SAF, or keep it only in a non-Play flavour.
- **`android:requestLegacyExternalStorage="true"`** is a no-op on API 30+; remove once storage is fixed.
- `app/src/main/AndroidManifest_ENABLED.xml` is a stale, unused duplicate — delete it.
- `disabled_sources/` duplicates live code. Either delete it or add a README explaining it is
  archive-only; it must never be added to `sourceSets`.

### P2 — quality
- 6 unit test classes exist but have never run in CI (they are gated behind lint). Expect failures.
- Detekt runs with defaults (`./gradlew detekt`) and is not enforced.
- No instrumented tests; `androidTest` deps are declared but `app/src/androidTest` does not exist.

---

## 5. Guardrails (things that will silently break the build)

| Don't | Why |
|---|---|
| Re-add `package=` to `AndroidManifest.xml` | AGP 8 error; namespace comes from build.gradle |
| Hardcode `org.gradle.java.home` | Breaks every machine whose JDK path differs |
| Copy files out of `disabled_sources/` | Same fqcn already exists in `app/src/main/java` → duplicate class |
| Regenerate `ktlint` baseline to "fix" lint | Hides real violations; fix code instead |
| Change `companion/` or `src/` (React app) | Out of scope; desktop build is already green |
| Bump `versionCode`/`versionName` casually | `1.1` / `2` is the current shipped-format; bump deliberately per release |

---

## 6. CI

`.github/workflows/build-and-test.yml`, triggers on push/PR to `main` and `develop`
(a PR from `arena/286bab8b-calcvault` is therefore the fastest way to get a real `assembleDebug` result).

Pipeline: `lint (ktlintCheck)` → `build (assembleDebug)` + `unit-tests (testDebugUnitTest)` →
`integration-tests (scripts/verify_feature_integration.py)`; `companion-deb` runs in parallel and
is already green; `result` fails the run if any of those five fail.
