# AGENTS.md — MyMangaPDFReader-Android

Concise maintenance guide for `AliyanSiddiqui001/MyMangaPDFReader-Android`.

## Project Overview
- **Type:** Single-module Android application (`:app`)
- **Application ID / Namespace:** `com.aliyan.mangapdfreader`
- **Root project name:** `MyMangaPDFReader`
- **Languages:** Kotlin (JVM target 17) and XML layouts/resources
- **SDK Levels:** `minSdk = 26`, `compileSdk = 34`, `targetSdk = 34`
- **Version:** `versionCode = 1`, `versionName = "1.0"`
- **AGP / Kotlin / Gradle:** AGP `8.5.2`, Kotlin `1.9.24`, Gradle `8.7` (CI)

## Architecture
- **Single-Activity, View-based Android app** (no Fragments, no Jetpack Compose, no Navigation Component, no Room/database observed).
- **Entry point:** `MainActivity` (`app/src/main/java/com/aliyan/mangapdfreader/MainActivity.kt`), declared as `MAIN` / `LAUNCHER` in `AndroidManifest.xml` with `configChanges="orientation|screenSize|keyboardHidden"` and `windowSoftInputMode="adjustResize"`.
- **UI approach:** XML layout (`activity_main.xml`) using `FrameLayout`, Material Components (`Theme.MaterialComponents.DayNight.NoActionBar`), and custom `View` subclasses. No ViewBinding or DataBinding is enabled; views are bound via `findViewById`.
- **Document opening:** Uses Android Storage Access Framework (`ActivityResultContracts.OpenDocument()`) on a background single-thread executor (`Executors.newSingleThreadExecutor()`).
- **Reading modes (from `activity_main.xml` & `MainActivity.kt`):**
  - `Manga (RTL)` (`btnModeMangaRtl`)
  - `Comic (LTR)` (`btnModeComicLtr`)
  - `Prose (Scroll)` (`btnModeProse`) with theme options (`Original`, `Sepia`, `Black`)
- **Additional features (from `activity_main.xml` & source filenames):**
  - Page navigation (`btnEdgeLeft`, `btnEdgeRight`, `etPageNumber`, `tvTotalPages`)
  - Word selection action pill (`Copy`, `Define (AI)`)
  - AI Snip overlay (`btnAiSnip`, `SnipOverlayView`) and `IncognitoAiSheet`
  - Debug log copy (`btnCopyDebugLog`, `ReaderDiagnostics`)
- **Database / Storage:** No local database dependencies present. `android:allowBackup="false"` and `android:usesCleartextTraffic="false"` in `AndroidManifest.xml`. Only `INTERNET` permission is declared.

## Source Directory Structure
- `app/src/main/AndroidManifest.xml` — App manifest, permissions, and `MainActivity` declaration
- `app/src/main/java/com/aliyan/mangapdfreader/`
  - `MainActivity.kt` — Main entry point, toolbar/HUD lifecycle, PDF open flow, word/snip wiring
  - `PdfPageEngine.kt` — PDF rendering engine (paired with `com.artifex.mupdf:fitz`)
  - `ReaderCanvasView.kt` — Custom view for displaying rendered pages
  - `LanczosResampler.kt` — Image resampling utility
  - `SnipOverlayView.kt` — Custom overlay view for AI Snip selection
  - `IncognitoAiSheet.kt` — AI sheet UI/controller (wiped on new PDF open)
  - `ReaderDiagnostics.kt` — Diagnostic event logging
- `app/src/main/res/layout/activity_main.xml` — Full-screen reader layout, edge nav buttons, top toolbar, prose theme row, bottom page bar, word action pill, and snip overlay
- `app/src/main/res/values/themes.xml` — Dark Material theme (`#141414` background, `#0078D4` primary)

## Dependencies (`app/build.gradle.kts`)
- `androidx.core:core-ktx:1.13.1` — Kotlin extensions for Android core APIs
- `androidx.appcompat:appcompat:1.7.0` — AppCompatActivity and backwards-compatible UI support
- `com.google.android.material:material:1.12.0` — Material Components styling and widgets
- `androidx.webkit:webkit:1.11.0` — Android WebKit support library
- `com.artifex.mupdf:fitz:1.28.5` — MuPDF Fitz native PDF rendering library (from `https://maven.ghostscript.com`)

Repositories in `settings.gradle.kts`: `google()`, `mavenCentral()`, `https://maven.ghostscript.com`, and `https://jitpack.io`.

## Existing Coding Conventions
- Views are accessed with `findViewById` and `private lateinit var` properties in `MainActivity`.
- UI state updates from background threads are dispatched via `runOnUiThread` with lifecycle guards (`activityDestroyed`, `isFinishing`, `isDestroyed`).
- Inline hex colors and `textAllCaps="false"` are used directly in `activity_main.xml`.
- Document lifecycle synchronization uses a lock object (`documentLifecycleLock`) and `@Volatile` flags.
- Diagnostic events are logged via `ReaderDiagnostics.record(...)`.

## Build Workflow
- **Workflow file:** `.github/workflows/build.yml`
- **Trigger:** `workflow_dispatch` (manual)
- **Environment:** `ubuntu-latest`, JDK 17 (`temurin`), Gradle `8.7`
- **Build command:** `gradle assembleDebug --no-daemon`
- **Artifact name:** `MyMangaPDFReader-MotoG84`
- **APK output path:** `app/build/outputs/apk/debug/app-debug.apk`
- **Release config:** `isMinifyEnabled = false`

## Rules for Safe, Minimal Modifications
- Keep changes tightly scoped to the requested task; do not refactor unrelated files.
- Preserve existing `MainActivity` lifecycle guards (`activityDestroyed`, `documentLifecycleLock`) and `runOnUiThread` checks when touching async PDF/UI code.
- Keep `settings.gradle.kts` repositories intact (especially `maven.ghostscript.com` for MuPDF Fitz).
- Do not modify `AndroidManifest.xml` permissions or security flags (`allowBackup="false"`, `usesCleartextTraffic="false"`) unless explicitly requested.
- Avoid introducing new dependencies (Compose, ViewBinding, Room, Navigation, etc.) unless explicitly requested.
- Follow the existing `findViewById` + XML layout pattern for UI changes.
- Verify the exact file before editing; do not assume missing files (e.g., no `README.md` or unit test suite exists in the repo).
- Understand the requested change before editing; inspect only the relevant source files and reuse existing components.
- Preserve all existing functionality and make the smallest possible code changes.
- Do not run APK builds, Gradle builds, or Android emulators unless explicitly requested. The user tests the APK generated through GitHub Actions.

## GitHub Workflow
- Work directly on `main`.
- Commit completed changes directly to `main` and push to GitHub.
- Use one descriptive commit per logical task.
- Never force-push or rewrite Git history.
- Report the commit hash and changed files after each commit.

## Resource Management
- Use `AGENTS.md` as the persistent project reference; do not repeatedly inspect the entire repository.
- Avoid unnecessary subagents, parallel agents, tool calls, and repeated explanations.
- Keep responses and reports concise.

