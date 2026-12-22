# Changelog

## [2.0.0] — 2026-12-22

### Added
- **Permanent Transactional Backup Ledger (`Ledger.kt`)**: Pure-JVM atomic snapshot store with schema versioning, backup recovery (`.bak`), legacy v1.x receipt migration, normalized content/source indexes, CSV export, and AES-256-GCM encrypted backup/restore.
- **21-State Backup Lifecycle State Machine**: Enforces valid transitions and strictly separates local transfer completion from cloud backup confirmation.
- **Permanent Content-Based Deduplication**: Hub checks the permanent ledger before accepting uploads — verified & deleted staging copies return `HAVE` with **0 bytes** re-uploaded across restarts, renames, and multiple senders.
- **Cloud Backup Verification Layer (`CloudVerification.kt`)**: Explicit capability detection (`UNAVAILABLE`, `USER_ASSISTED`, `PER_FILE_SUPPORTED`) and per-destination isolation. Honest `GooglePhotosAppVerifier` explains official API restrictions and never fabricates confirmation.
- **Safe Storage Cleanup Engine (`CleanupAndStorage.kt`)**: Enforces all 9 strict deletion safety rules, crash-safe pending-delete journaling, configurable schedules (default: every 5 hours), and dry-run support.
- **Intelligent Storage Manager**: Real-time `StatFs` monitoring, configurable free-space reserve (default `max(5 GB, 10%)`), pressure detection, and clean `ERR STORAGE_FULL` pause before exhaustion.
- **Event-Driven Android Automation (`Automation.kt`)**: Non-internet Wi-Fi `ConnectivityManager.NetworkCallback`, debounced `MediaStore` `ContentObserver`, `JobScheduler` cleanup jobs, `LOCKED_BOOT_COMPLETED` / `MY_PACKAGE_REPLACED` recovery, and device telemetry (battery, charging, temperature).
- **Trusted Home Wi-Fi Policy & Backoff (`Automation.kt`)**: Configurable trusted SSIDs (always paired with ECDSA cert pinning), exponential backoff with jitter, and secret-redacted `DiagnosticLog` ring buffer.
- **Embedded Local Web Dashboard (`WebDashboard.kt`)**: Optional, token-authenticated, zero-CDN HTML5/CSS3/JS dashboard hosted on port `8788` with SSE live updates, SVG speed graph, ledger search/filter, CSV export, and live logs.
- **Material 3 Light/Dark Android Dashboards**: Redesigned Hub & Sender views displaying live speed in both **MB/s** and **Mbps**, storage overview, cloud verification limitations, cleanup schedule controls, and background setup guidance.
- **Windows v2.0 Enhancements**: Optional launch-at-startup toggle (`HKCU\...\Run`), ledger summary card, Mbps speed display, diagnostic log copy, and `jpackage` version `2.0.0`.
- **Comprehensive v2.0 Test Suite (`LanternV2Test.kt`)**: Automated tests covering ledger persistence, deleted-file dedup, state transitions, honest cloud verification, all 9 cleanup rules, crash recovery, storage full, encrypted backup/restore, and web dashboard auth.

### Changed
- Android `versionCode` incremented to `2`, `versionName` updated to `2.0.0`.
- `SafTree.create()` now sets proper image/video MIME types on creation for smoother Google Photos discovery.
- GitHub Actions workflow runs builds on `main` pushes while publishing releases only on `v*` tags.
