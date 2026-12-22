# Lantern v2.0 — Repository Map

```text
.
├── build.gradle.kts                   # Root Gradle plugin config
├── settings.gradle.kts                # Modules: :core, :android, :windows, :tests:ui
├── Build-Windows.ps1                  # Windows x64 jpackage bundle builder (v2.0.0)
├── .github/workflows/release.yml      # CI build & release pipeline (Android + Windows)
│
├── core/                              # Shared pure-Kotlin/JVM engine (no native DB deps)
│   └── src/main/kotlin/dev/lantern/core/
│       ├── Engine.kt                  # v2.0 Engine orchestrating Hub/Sender, Ledger, Cleanup, Web UI
│       ├── Network.kt                 # TLS 1.2/1.3, cert pinning, IPv4/IPv6 discovery, pipelined sync, Hub
│       ├── Storage.kt                 # Atomic Book store, Tree interface, Catalog, Destination volume marker
│       ├── Ledger.kt                  # Permanent BackupRecord ledger, 21-state machine, legacy migration, AES-256-GCM backup
│       ├── CloudVerification.kt       # CloudVerifier interface, honest GooglePhotosAppVerifier, destination isolation
│       ├── CleanupAndStorage.kt       # 9-rule CleanupEligibilityEvaluator, CleanupEngine, StorageManager, schedules
│       ├── Automation.kt              # TrustedNetworkPolicy, FolderRule, BackoffPolicy, DiagnosticLog, formatters
│       └── WebDashboard.kt            # Embedded authenticated zero-CDN HTTP/HTTPS + SSE dashboard (:8788)
│   └── src/test/kotlin/dev/lantern/core/
│       ├── CoreRegressionTest.kt      # v1.x regression suite (resume, race conditions, security)
│       └── LanternV2Test.kt           # v2.0 suite (ledger dedup, state machine, 9 rules, crash recovery, web auth)
│
├── android/                           # Android app (API 28–36, Material 3 Compose)
│   ├── build.gradle.kts               # versionCode = 2, versionName = "2.0.0"
│   └── src/main/
│       ├── AndroidManifest.xml        # Permissions, LinkService, AutomationJobService, WakeReceiver
│       └── java/dev/lantern/android/
│           ├── MainActivity.kt        # Material 3 Light/Dark Hub & Sender dashboards
│           ├── LinkService.kt         # Foreground service, Wi-Fi/multicast/wake locks, alerts
│           ├── Automation.kt          # NetworkCallback, MediaStore observer, JobScheduler, telemetry, helpers
│           └── SafTree.kt             # Storage Access Framework Tree, MIME inference, MediaScanner trigger
│
├── windows/                           # Windows 11 x64 Compose Desktop app
│   └── src/main/kotlin/dev/lantern/windows/
│       ├── Main.kt                    # Desktop Sender/Hub UI, system tray, startup toggle, ledger summary
│       └── DiskTree.kt                # Filesystem Tree with symlink/junction traversal protection
│
├── PROJECT_STATE.md                   # Current implementation status & known API limitations
├── PROJECT_MAP.md                     # This file
├── CHANGELOG.md                       # Version history
└── README.md                          # User setup guide & physical-device test checklist
```
