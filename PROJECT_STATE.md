# Lantern v2.0 — Project State

**Target Version:** `2.0.0` (Android `versionCode = 2`)  
**Branch:** `main`  
**Primary Hub Target:** Samsung Galaxy A70 (Custom ROM, internal storage, permanently powered, Google Photos installed)  
**Senders:** Xiaomi 12 Pro, Redmi K20 Pro, Windows 11 Laptop, future Android devices

## Completed Architecture Upgrades

### P0 — Data Safety
- **Permanent Transactional Backup Ledger** ([`Ledger.kt`](core/src/main/kotlin/dev/lantern/core/Ledger.kt))
  - Pure-JVM atomic snapshot + fsync store (`ledger.v1.db` + `.bak` recovery) with schema versioning (`SCHEMA_VERSION = 1`).
  - Normalized content records keyed by `(cloudDestinationId, sha256)` and source references keyed by `(sourceDeviceId, sourceFileId)`.
  - Seamless legacy migration from v1.x `receipts.properties` (never resets existing history).
  - AES-256-GCM + PBKDF2WithHmacSHA256 encrypted export & restore (`exportEncrypted` / `importEncrypted`).
  - CSV export for audit and Web Dashboard.
- **21-State Backup State Machine** (`BackupState` + strict `ALLOWED_TRANSITIONS`).
- **Permanent SHA-256 Deduplication** integrated into `Hub.serve()` — even if verified staging copies are deleted from the Hub, senders still upload **0 bytes** for already-confirmed content.
- **Honest Cloud Verification Layer** ([`CloudVerification.kt`](core/src/main/kotlin/dev/lantern/core/CloudVerification.kt))
  - Explicitly reports `USER_ASSISTED` capability for `GooglePhotosAppVerifier`.
  - Clearly documents the March 2025 Google Photos Library API restriction (`photoslibrary.readonly` removed) and why third-party apps cannot verify arbitrary Google Photos app uploads.
  - Never fabricates proof from elapsed time, internet presence, notifications, MediaStore indexing, or missing files.
  - Isolates verification records strictly per `cloudDestinationId`.
- **Safe Cleanup Engine** ([`CleanupAndStorage.kt`](core/src/main/kotlin/dev/lantern/core/CleanupAndStorage.kt))
  - Enforces all 9 strict deletion safety rules via `CleanupEligibilityEvaluator`.
  - Crash-safe journal (`cleanup.pending.*`) with automatic startup reconciliation.
  - Protected-storage mode defaults ON when automatic per-file cloud verification is unavailable.

### P1 — Automation
- Android `AndroidNetworkMonitor` using `ConnectivityManager.NetworkCallback` explicitly **without** requiring `NET_CAPABILITY_INTERNET` or `NET_CAPABILITY_VALIDATED` (offline LAN Wi-Fi works).
- Process network binding to Wi-Fi prevents routing local transfers over mobile data.
- Debounced `MediaStore` `ContentObserver` for immediate new photo/video detection.
- Platform `JobScheduler` (`AutomationJobService`) for persistent periodic cleanup checks (default every 5 hours).
- `WakeReceiver` handles `BOOT_COMPLETED`, `LOCKED_BOOT_COMPLETED`, and `MY_PACKAGE_REPLACED`.
- `TrustedNetworkPolicy` and `BackoffPolicy` with jitter in [`Automation.kt`](core/src/main/kotlin/dev/lantern/core/Automation.kt).
- Optional Windows startup toggle (`HKCU\Software\Microsoft\Windows\CurrentVersion\Run`).

### P2 — Storage & Performance
- `StorageManager` monitors real-time capacity via `StatFs`, reserves `max(5 GB, 10%)` by default, attempts eligible cleanup before pausing, and returns `ERR STORAGE_FULL` without losing data.
- Existing 512 KB 8-chunk TLS pipelining, SHA-256 verification, and byte-exact resume preserved.
- Real transfer speed shown in both **MB/s** and **Mbps**.

### P3 — User Experience & Local Web Dashboard
- Modern Material 3 Android UI with **Light & Dark theme** toggle ([`MainActivity.kt`](android/src/main/java/dev/lantern/android/MainActivity.kt)).
- Dedicated Hub Dashboard (battery, charging, temp, uptime, storage bar, ledger stats, cloud limitations card, cleanup schedule selector, paired devices, Web UI toggle, copy diagnostic logs).
- Dedicated Sender Dashboard (paired Hub, trusted Wi-Fi config, background battery setup guide, MB/s & Mbps speed, recent activity).
- Optional, token-authenticated, zero-CDN embedded **Local Web Dashboard** (`http://<HUB_IP>:8788`) with SSE live updates, SVG speed graph, ledger search/filter, CSV export, and live logs ([`WebDashboard.kt`](core/src/main/kotlin/dev/lantern/core/WebDashboard.kt)).

### P4 — Tests, Docs & CI
- Comprehensive unit & integration test suite ([`LanternV2Test.kt`](core/src/test/kotlin/dev/lantern/core/LanternV2Test.kt)).
- GitHub Actions updated to run builds on `main` pushes and publish releases on `v*` tags.

## Known Technical Limitation
- **Automatic per-file Google Photos cloud backup confirmation**: Unavailable via official Google Photos / Android APIs for media uploaded by the Google Photos Android app. As a result, Lantern keeps automatic deletion blocked in Google Photos App mode. Recommended workflow: use **Google Photos → Free up space** on the Samsung A70 Hub (Google Photos itself only deletes items it confirms are backed up), or confirm verified batches manually. Lantern's permanent ledger guarantees removed files are never re-uploaded.

## Build Verification Note
- Local devbox Maven Central mirror returned HTTP 429 during offline Gradle dependency resolution, so final Android APK, Windows x64 package, and JUnit execution should be verified in the triggered **GitHub Actions** run on `main`.
