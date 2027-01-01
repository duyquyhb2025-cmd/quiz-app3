# Quiz Key v2.1 — AI Multiple-Choice Scanner & Smart Answer Recognition (Android)

## Architecture

- **Language & UI**: Kotlin `2.0.21`, Jetpack Compose + Material 3 (Light / Dark + Dynamic Color)
- **App Identity**: `com.quizkey.app` (`versionCode = 3`, `versionName = "2.1.0"`, `minSdk = 26`, `targetSdk = 35`)
- **Persistence**: Room / SQLite **v2** (`quizzes`, `questions`, `correction_history`, `selection_logs`) with exported schema (`app/schemas/`) and safe non-destructive `MIGRATION_1_2` (no `fallbackToDestructiveMigration()`), plus atomic WorkManager daily JSON snapshots with checksum validation.
- **Backup & Restore**: Checksummed **v2** JSON format (SHA-256 integrity verification, backward-compatible with v1 backups), full staging/validation before any write, duplicate-fingerprint skipping, transactional rollback, and Android SAF file export/import.
- **Security**: AndroidX `EncryptedSharedPreferences` for AI API keys (`allowBackup="false"`), explicit encryption-status reporting, HTTPS endpoint enforcement (HTTP allowed only for localhost), Gemini key sent via `x-goog-api-key` header (never URL query strings), and secret redaction from error messages.
- **OCR**: Google ML Kit Text Recognition (`com.google.mlkit:text-recognition:16.0.1`) with memory-safe EXIF-oriented downsampling, row-aware multi-column ordering, multi-page batch import, confidence & ambiguous-token tracking, and Android 14+ compliant `MediaProjection` screenshot capture.
- **AI Solver**: Configurable REST client supporting **Google Gemini**, **OpenAI-compatible**, and **Anthropic Claude** endpoints with structured JSON proposal parsing/recovery, bounded exponential backoff + jitter, coroutine cancellation, and strict separation (`AI_PROPOSED` / `NEEDS_REVIEW` — never automatically `VERIFIED`).
- **Matching Engine (`matching/`)**: Deterministic, offline 6-stage pipeline with centralized `MatchingConfig`:
  1. Exact normalized stem (English & Vietnamese diacritics preserved, zero-width chars stripped, pre-NFKC math superscript/subscript preservation)
  2. Order-independent SHA-256 full & stem fingerprints
  3. Combined lexical similarity (Dice bigram, Levenshtein, char 3-gram, word bigram/token overlap)
  4. Offline semantic token similarity (never authorizes auto-selection alone)
  5. Content-based answer resolution (`resolveAnswerContent`) with logical/negation conflict blocking (`Đúng` ≠ `Không đúng`, `Có` ≠ `Không có`, `Luôn luôn` ≠ `Không bao giờ`, `Tất cả` ≠ `Một số`), numeric/operator/percent guards, and duplicate/near-duplicate detection
  6. Decision engine returning `AUTO_SELECT`, `CONFIRM_REQUIRED`, `BLOCK_NO_AUTO`, `CONFLICT_MANUAL_REVIEW`, or `NO_MATCH` with full evidence & competing-candidate metadata.
- **Automation (`autoselect/`)**: Coordinate-independent `AccessibilityService` with `AutomationMode` (`OFF`, `DRY_RUN`, `CONFIRM_BEFORE_SELECT`, `AUTO_SELECT`), per-quiz permissions, candidate caching, submit-button safety guard, stale-node checks, and post-click state verification.

## Modules

1. `scanner/` — Camera (`FileProvider` + cache pruning) & Android 14+ `MediaProjection` screenshot capture
2. `ocr/` — ML Kit OCR, downsampling, EXIF orientation, multi-column ordering & confidence tracking
3. `ai/` — Configurable AI provider store, endpoint validation & structured JSON REST solver
4. `matching/` — Vietnamese/math-aware `TextNormalizer`, fingerprinting & 6-stage `QuestionMatcher`
5. `database/` — Room v2 entities, DAOs, non-destructive `MIGRATION_1_2` & checksummed backup/restore
6. `correction/` — Transactional manual correction, fingerprint recalculation & `correction_history`
7. `autoselect/` — Safe `AccessibilityService` with modes, guards & post-click verification
8. `workers/` — Atomic periodic local JSON backup worker with previous-snapshot rotation
9. `ui/` — 7 Material 3 screens (`HomeDashboard`, `ScanQuestions`, `AiResults`, `SavedLibrary`, `QuizDetails`, `AutoSelectSettings`, `DataManagement`)

## Building & Testing

### Option 1: GitHub Actions
1. Push this repository to GitHub.
2. Open the **Actions** tab → **Build Android APK** (`.github/workflows/build-apk.yml`).
3. The workflow uses Node.js 24-native actions (`actions/checkout@v7`, `actions/setup-java@v6`, `gradle/actions/setup-gradle@v6` with `cache-provider: basic`, `actions/upload-artifact@v7`) and runs `gradle testDebugUnitTest --no-daemon`, `gradle lintDebug --no-daemon`, and `gradle assembleDebug --no-daemon` on Gradle `8.10.2` / JDK 17.
4. On failure, unit test and lint reports are uploaded as the `quiz-key-debug-reports` artifact.

### Option 2: Local Gradle / Android Studio
- Requires **Gradle 8.9+** (CI uses **8.10.2**), **JDK 17+**, and **Android SDK 35**.
- Run:
  ```bash
  gradle testDebugUnitTest lintDebug assembleDebug
  ```
- Output APK: `app/build/outputs/apk/debug/app-debug.apk`
