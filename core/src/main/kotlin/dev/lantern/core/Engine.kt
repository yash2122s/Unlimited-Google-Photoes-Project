package dev.lantern.core

import java.io.Closeable
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.concurrent.thread

const val LANTERN_VERSION = "2.2.1"

data class DeviceTelemetry(
    val batteryPercent: Int = -1,
    val charging: Boolean = false,
    val temperatureC: Double = 0.0,
    val cpuPercent: Double = -1.0,
    val ramUsedBytes: Long = -1L,
    val ramTotalBytes: Long = -1L,
    val batteryVoltageMv: Int = -1,
    val thermalStatus: String = "NORMAL"
)

class Engine(
    val dir: File,
    val device: String,
    val tree: (String) -> Tree,
    val online: () -> Boolean,
    private val stagingDirResolver: (String) -> File? = { key -> runCatching { File(key).takeIf { it.isDirectory } }.getOrNull() },
    private val ssidProvider: () -> String? = { null },
    private val telemetryProvider: () -> DeviceTelemetry = { DeviceTelemetry() },
    private val spaceProvider: (File) -> Pair<Long, Long> = { f -> f.totalSpace.coerceAtLeast(0L) to f.usableSpace.coerceAtLeast(0L) },
    private val nodePathResolver: (String, Node) -> String = { _, node -> node.id }
) {
    companion object {
        private val hashPool = Executors.newFixedThreadPool(
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        ) { r -> Thread(r, "lantern-hash").apply { isDaemon = true } }
    }

    val settings = Book(File(dir, "settings.properties"))
    val identity = Identity(settings, device)
    private val catalog = Book(File(dir, "verified.properties"))
    private val journal = Book(File(dir, "partials.properties"))
    private val receipts = Book(File(dir, "receipts.properties"))
    private val hashCache = Book(File(dir, "hashes.properties"))

    // Lantern v2.0 subsystems
    val logs = DiagnosticLog(500)
    val ledger = LedgerStore(File(dir, "ledger"))
    val cloudManager = CloudVerificationManager(settings, ledger)
    val storageManager = StorageManager(settings, ledger, cloudManager, spaceProvider)
    val cleanupEngine = CleanupEngine(settings, journal, ledger, cloudManager, logs)
    val dashboardAuth = DashboardAuthManager(dir) { settings["webDashboardToken"] }
    val telemetryHistory = TelemetryHistory(720)
    private val backoff = BackoffPolicy(initialMs = 3_000L, maxMs = 60_000L)
    val startedAtMs: Long = System.currentTimeMillis()

    private val historyLock = Any()
    private val wakeSignal = java.util.concurrent.Semaphore(0)

    @Volatile var message = "Choose a folder to get started"
    @Volatile var pending = 0
    @Volatile var lastScan = ""
    @Volatile var lastError = ""
    @Volatile var transfer = TransferProgress()
    @Volatile var history: List<TransferEvent> = emptyList()
    @Volatile var requestTick = 0
    @Volatile var lastSyncAt: Long = 0L
    @Volatile var webDashboard: WebDashboardServer? = null
        private set
    @Volatile private var generation = 0L
    @Volatile private var worker: Thread? = null
    @Volatile private var hub: Hub? = null
    @Volatile private var activeWire: Closeable? = null

    val receiving get() = settings["mode"] == "hub"
    val enabled get() = settings["enabled"] == "yes"
    val paired get() = settings["pin"].isNotEmpty() && settings["token"].isNotEmpty()
    val folder get() = settings[if (receiving) "destination" else "source"]
    val peers get() = settings.entries("peer.")
    val pairRequests get() = identity.pendingRequests()
    val hubName get() = settings["hubName"]
    val webDashboardEnabled get() = settings["webDashboardEnabled"] == "yes"
    val webDashboardToken: String
        get() = settings["webDashboardToken"].ifEmpty {
            secret().take(16).also { settings.put("webDashboardToken" to it) }
        }
    val connectedSenders: List<String> get() = hub?.activeSenders?.toList().orEmpty()

    init {
        val migrated = ledger.migrateFromLegacy(receipts, cloudManager.destinationId)
        if (migrated > 0) logs.info("LEDGER", "Migrated $migrated legacy receipt(s) into permanent backup ledger")
        if (ledger.recoveredFromBackup) logs.warn("LEDGER", "Recovered permanent backup ledger from backup snapshot")
        if (settings["lastSyncAt"].isNotEmpty()) lastSyncAt = settings["lastSyncAt"].toLongOrNull() ?: 0L
    }

    fun trustedNetworkPolicy(): TrustedNetworkPolicy {
        val ssids = settings["trustedSsids"].split('|').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return TrustedNetworkPolicy(
            trustedSsids = ssids,
            requireTrustedSsid = settings["requireTrustedSsid"] == "yes",
            autoSyncEnabled = settings["autoSyncEnabled"].ifEmpty { "yes" } == "yes",
            wifiOnly = true
        )
    }

    fun setTrustedSsids(ssids: Set<String>, requireMatch: Boolean) {
        settings.put(
            "trustedSsids" to ssids.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("|"),
            "requireTrustedSsid" to if (requireMatch) "yes" else ""
        )
        logs.info("NETWORK", "Updated trusted Wi-Fi list (${ssids.size} entries, requireMatch=$requireMatch)")
    }

    fun isCurrentNetworkTrusted(): Boolean = trustedNetworkPolicy().isNetworkAllowed(ssidProvider(), online())

    fun clearHistory() { synchronized(historyLock) { history = emptyList() } }

    private fun recordEvent(event: TransferEvent) {
        synchronized(historyLock) {
            history = (listOf(event) + history).take(100)
        }
    }

    fun storageSnapshot(): StorageSnapshot {
        val staging = stagingDirResolver(folder) ?: dir
        return storageManager.snapshot(staging)
    }

    fun runCleanupNow(dryRun: Boolean = false): CleanupReport {
        val staging = stagingDirResolver(folder)
            ?: return CleanupReport(0, 0, 0L, "Staging folder path unavailable for direct cleanup")
        val report = cleanupEngine.runCleanup(staging, dryRun = dryRun, forceManual = true)
        if (!dryRun && report.deleted > 0) {
            recordEvent(TransferEvent(System.currentTimeMillis(), "Cleanup complete · ${report.deleted} removed", "Reclaimed ${formatBytes(report.bytesReclaimed)}", true))
        }
        return report
    }

    fun recordTelemetrySample(): DeviceTelemetry {
        val tel = runCatching { telemetryProvider() }.getOrDefault(DeviceTelemetry())
        val st = storageSnapshot()
        val ramPct = if (tel.ramTotalBytes > 0L && tel.ramUsedBytes >= 0L) (100.0 * tel.ramUsedBytes / tel.ramTotalBytes).coerceIn(0.0, 100.0) else -1.0
        val storagePct = if (st.totalBytes > 0L) (100.0 * st.usedBytes / st.totalBytes).coerceIn(0.0, 100.0) else 0.0
        telemetryHistory.record(
            TelemetrySample(
                timestamp = System.currentTimeMillis(),
                cpuPercent = tel.cpuPercent,
                ramPercent = ramPct,
                batteryPercent = tel.batteryPercent,
                temperatureC = tel.temperatureC,
                speedBps = transfer.bytesPerSec,
                storageUsedPercent = storagePct
            )
        )
        return tel
    }

    fun controlService(service: String, action: String): String {
        logs.info("SERVICE", "$service -> $action")
        return when (service.lowercase() to action.lowercase()) {
            "hub" to "restart", "sync" to "restart" -> { stop(); if (enabled) start(); "Restarted" }
            "hub" to "stop", "sync" to "pause" -> { enable(false); "Paused" }
            "hub" to "start", "sync" to "resume" -> { enable(true); "Running" }
            "discovery" to "rescan", "scanner" to "rescan", "scanner" to "reindex" -> { scanNow(); "Scan triggered" }
            "cleanup" to "run" -> {
                val r = runCleanupNow()
                "Deleted ${r.deleted}, skipped ${r.skipped} (${formatBytes(r.bytesReclaimed)})"
            }
            "database" to "backup" -> {
                val out = File(dir, "ledger-backup-${System.currentTimeMillis()}.enc")
                exportLedgerBackup(out, webDashboardToken.padEnd(8, '0'))
                "Saved ${out.name}"
            }
            else -> "No action performed for $service/$action"
        }
    }

    @Volatile var thermalPaused: Boolean = false
        private set

    fun isThermallyPaused(): Boolean {
        val tel = runCatching { telemetryProvider() }.getOrDefault(DeviceTelemetry())
        val pauseC = settings["thermalPauseC"].toDoubleOrNull()?.coerceIn(38.0, 55.0) ?: 45.0
        val resumeC = (pauseC - 5.0).coerceAtLeast(32.0)
        if (!thermalPaused && tel.temperatureC >= pauseC) {
            thermalPaused = true
            logs.warn("THERMAL", "Battery temperature ${tel.temperatureC}°C >= ${pauseC}°C — pausing incoming transfers")
            recordEvent(TransferEvent(System.currentTimeMillis(), "Thermal Guard paused transfers", "${tel.temperatureC}°C (resumes at ${resumeC}°C)", false))
        } else if (thermalPaused && tel.temperatureC > 0.0 && tel.temperatureC <= resumeC) {
            thermalPaused = false
            logs.info("THERMAL", "Battery cooled to ${tel.temperatureC}°C — resuming transfers")
            recordEvent(TransferEvent(System.currentTimeMillis(), "Thermal Guard resumed transfers", "${tel.temperatureC}°C", true))
        }
        return thermalPaused
    }

    fun dashboardSnapshot(): DashboardSnapshot {
        val tel = recordTelemetrySample()
        return DashboardSnapshot(
            version = LANTERN_VERSION,
            deviceName = device,
            mode = if (receiving) "Hub (Receiver)" else "Sender",
            status = if (thermalPaused) "Paused (Thermal Guard)" else message,
            uptime = formatUptime(startedAtMs),
            localIps = localLanIps(),
            pairedDevices = peers.values.toList(),
            batteryPercent = tel.batteryPercent,
            charging = tel.charging,
            temperatureC = tel.temperatureC,
            cpuPercent = tel.cpuPercent,
            ramUsedBytes = tel.ramUsedBytes,
            ramTotalBytes = tel.ramTotalBytes,
            batteryVoltageMv = tel.batteryVoltageMv,
            thermalStatus = if (thermalPaused) "CRITICAL_PAUSED" else tel.thermalStatus,
            activeTransfer = transfer,
            ledgerStats = ledger.stats(cloudManager.destinationId),
            storage = storageSnapshot(),
            cloudCapability = cloudManager.capability.name,
            cloudLimitation = cloudManager.limitationMessage,
            cleanupSchedule = cleanupEngine.schedule().label,
            nextCleanupAt = cleanupEngine.nextCheckAt(),
            lastCleanupAt = cleanupEngine.lastCleanupAt,
            autoSyncEnabled = trustedNetworkPolicy().autoSyncEnabled,
            lastError = lastError,
            history = history,
            cleanupHistory = cleanupEngine.history,
            connectedSenders = connectedSenders,
            enabled = enabled
        )
    }

    @Synchronized fun setWebDashboard(enable: Boolean, localOnly: Boolean = false, useHttps: Boolean = false) {
        settings.put("webDashboardEnabled" to if (enable) "yes" else "")
        if (!enable) {
            webDashboard?.close()
            webDashboard = null
            logs.info("WEB", "Local web dashboard stopped")
            return
        }
        if (webDashboard?.isRunning == true) return
        val server = WebDashboardServer(
            port = WEB_DASHBOARD_PORT,
            bindLocalOnly = localOnly,
            accessToken = webDashboardToken,
            snapshotProvider = { dashboardSnapshot() },
            ledgerProvider = { ledger },
            logsProvider = { logs },
            onRunCleanup = { runCleanupNow(dryRun = false) },
            sslIdentity = if (useHttps) identity else null,
            authManager = dashboardAuth,
            telemetryHistory = telemetryHistory,
            stagingDirProvider = { stagingDirResolver(folder) },
            onServiceAction = { svc, act -> controlService(svc, act) },
            peersProvider = { peers },
            onRevokePeer = { key -> settings.put(key to ""); logs.info("PAIR", "Revoked paired device via Web UI") },
            onUpdateSettings = { key, value ->
                when (key) {
                    "cleanupSchedule" -> cleanupEngine.setSchedule(CleanupSchedule.fromKey(value))
                    "reserveGb" -> settings.put("reserveGb" to value.toLongOrNull()?.coerceIn(1L, 500L)?.toString().orEmpty())
                    "autoSyncEnabled" -> settings.put("autoSyncEnabled" to if (value == "true" || value == "yes") "yes" else "no")
                    "thermalPauseC" -> settings.put("thermalPauseC" to value.toDoubleOrNull()?.coerceIn(38.0, 55.0)?.toString().orEmpty())
                }
            },
            onCloudConfirm = { sha256, note ->
                if (sha256 == "ALL") {
                    var count = 0
                    val destId = cloudManager.destinationId
                    for (rec in ledger.allRecords()) {
                        if (rec.cloudDestinationId == destId && rec.integrityStatus == IntegrityStatus.VERIFIED && !rec.isCloudConfirmedFor(destId)) {
                            if (cloudManager.confirmUserAssisted(rec.sha256, note) != null) count++
                        }
                    }
                    logs.info("CLOUD", "User confirmed $count file(s) backed up in Google Photos")
                    count
                } else {
                    val res = cloudManager.confirmUserAssisted(sha256, note)
                    if (res != null) {
                        logs.info("CLOUD", "User confirmed ${res.originalFilename} backed up in Google Photos")
                        1
                    } else 0
                }
            },
            onToggleProtect = { sha256, protect ->
                ledger.markProtected(cloudManager.destinationId, sha256, protect) != null
            }
        )
        runCatching {
            server.start()
            webDashboard = server
            logs.info("WEB", "HomeDroid web dashboard started at ${server.urlHint(localLanIps().firstOrNull())}")
        }.onFailure {
            logs.error("WEB", "Failed to start web dashboard: ${it.message}")
            message = "Web dashboard failed to start: ${it.message}"
        }
    }

    fun exportLedgerBackup(target: File, passphrase: String) {
        ledger.exportEncrypted(target, passphrase)
        logs.info("LEDGER", "Exported encrypted backup ledger to ${target.name}")
    }

    fun importLedgerBackup(source: File, passphrase: String, replace: Boolean = false): Int {
        val count = ledger.importEncrypted(source, passphrase, replace)
        logs.info("LEDGER", "Imported $count record(s) from encrypted backup ledger")
        return count
    }

    fun mode(hubMode: Boolean) {
        if (receiving == hubMode) return
        stop()
        settings.put("mode" to if (hubMode) "hub" else "send", "enabled" to "")
        pending = 0; lastScan = ""; message = "Choose a folder or press Start"
        logs.info("MODE", "Switched mode to ${if (hubMode) "Hub" else "Sender"}")
    }

    fun choose(key: String) {
        val marker = if (receiving) Destination.select(tree(key)).marker else ""
        stop()
        if (receiving) settings.put("destination" to key, "marker" to marker)
        else settings.put("source" to key)
        message = "Folder selected"
        logs.info("FOLDER", "Selected ${if (receiving) "destination" else "source"} folder")
        if (enabled) start()
    }

    fun pairWith(code: String) {
        check(online()) { "Connect to the local Wi-Fi network" }
        val trimmed = code.trim()
        val l = if (trimmed.matches(Regex("\\d{6}(@.+)?"))) pairByCode(trimmed, device) else pair(trimmed, device)
        settings.put("pin" to l.pin, "token" to l.token, "address" to l.host, "hubName" to l.name)
        message = "Paired with " + l.name
        logs.info("PAIR", "Paired permanently with ${l.name} (${l.host})")
        recordEvent(TransferEvent(System.currentTimeMillis(), "Paired with ${l.name}", l.host, true))
        if (enabled) { start(); if (wakeSignal.availablePermits() == 0) wakeSignal.release() }
    }

    fun requestPairWith(hub: NearbyHub, onCode: (String) -> Unit = {}) {
        check(online()) { "Connect to the local Wi-Fi network" }
        val l = requestPair(hub, device, onCode)
        settings.put("pin" to l.pin, "token" to l.token, "address" to l.host, "hubName" to l.name)
        message = "Paired with " + l.name
        logs.info("PAIR", "Paired via Nearby Hub with ${l.name} (${l.host})")
        recordEvent(TransferEvent(System.currentTimeMillis(), "Paired with ${l.name}", l.host, true))
        if (enabled) { start(); if (wakeSignal.availablePermits() == 0) wakeSignal.release() }
    }

    fun respondPair(id: String, accept: Boolean) {
        identity.respondRequest(id, accept)
        requestTick++
        logs.info("PAIR", "Incoming pair request ${if (accept) "accepted" else "declined"}")
    }

    fun disconnectHub() {
        stop()
        settings.put("pin" to "", "token" to "", "address" to "", "hubName" to "", "lastDestination" to "", "enabled" to "")
        pending = 0; lastScan = ""; message = "Disconnected from Hub"
        logs.info("PAIR", "Disconnected from Hub")
        recordEvent(TransferEvent(System.currentTimeMillis(), "Disconnected from Hub", "", true))
    }

    fun scanNow() {
        if (!enabled) { enable(true); return }
        if (wakeSignal.availablePermits() == 0) wakeSignal.release()
    }

    fun triggerNetworkChanged() {
        if (enabled && wakeSignal.availablePermits() == 0) {
            logs.info("NETWORK", "Network state changed — waking sync monitor")
            wakeSignal.release()
        }
    }

    fun enable(on: Boolean) {
        settings.put("enabled" to if (on) "yes" else "")
        if (on) start() else { stop(); message = "Paused" }
    }

    @Synchronized fun stop() {
        generation++
        identity.clearInvite()
        worker?.interrupt(); worker = null
        runCatching { activeWire?.close() }; activeWire = null
        hub?.close(); hub = null
        transfer = TransferProgress()
    }

    @Synchronized fun start() {
        if (!enabled) { stop(); return }
        if (worker?.isAlive == true) return
        stop()
        val gen = generation
        if (receiving && webDashboardEnabled && webDashboard?.isRunning != true) {
            setWebDashboard(true)
        }
        worker = thread(isDaemon = true, name = "lantern-monitor") {
            wakeSignal.drainPermits()
            var delay = 1500L
            var previous = emptyMap<String, Pair<Long, Long>>()
            var seenError = ""
            while (gen == generation) {
                try {
                    check(folder.isNotEmpty()) { "Choose a folder" }
                    if (receiving) {
                        val dest = Destination(tree(folder), settings["marker"])
                        dest.check()
                        check(online()) { "Waiting for local Wi-Fi" }
                        stagingDirResolver(folder)?.let { cleanupEngine.reconcileInterruptedCleanup(it) }
                        synchronized(this) {
                            if (gen != generation) return@thread
                            if (hub == null) {
                                hub = Hub(
                                    id = identity,
                                    dest = dest,
                                    cache = catalog,
                                    journal = journal,
                                    onProgress = { if (gen == generation) transfer = it },
                                    onEvent = { if (gen == generation) recordEvent(it) },
                                    onRequests = { if (gen == generation) requestTick++ },
                                    ledger = ledger,
                                    cloudDestinationId = { cloudManager.destinationId },
                                    storageCheck = { incoming ->
                                        if (isThermallyPaused()) false
                                        else {
                                            val dir = stagingDirResolver(folder)
                                            if (dir == null) true else storageManager.canAcceptBytes(dir, incoming)
                                        }
                                    },
                                    onBeforeStorageFull = {
                                        val dir = stagingDirResolver(folder)
                                        if (dir != null) cleanupEngine.runCleanup(dir)
                                    },
                                    onActiveTransfer = { path, active ->
                                        if (active) cleanupEngine.markActive(path) else cleanupEngine.unmarkActive(path)
                                    },
                                    onLog = { tag, msg -> logs.info(tag, msg) },
                                    stagingPathResolver = { node -> nodePathResolver(folder, node) }
                                ) { if (gen == generation) message = it }
                                message = "Listening for paired devices"
                                logs.info("HUB", "Hub listener started on port $PORT (v$LANTERN_VERSION)")
                            }
                        }
                        seenError = ""; lastError = ""
                        backoff.reset()
                    } else {
                        val source = tree(folder)
                        val files = source.walk().filter { it.node.media() }
                        val stamps = files.associate { it.node.id to (it.node.size to it.node.modified) }
                        val stable = files.filter { previous[it.node.id] == stamps[it.node.id] && it.node.size >= 0 }
                        previous = stamps
                        val batch = if (stable.size > 2) {
                            val tasks = stable.map { item ->
                                Callable {
                                    check(gen == generation)
                                    val token = source.changeToken(item.node)
                                    val sha = if (token != null) {
                                        val ck = "v2." + hash(source.key + "|" + item.node.id + "|" + token)
                                        hashCache[ck].takeIf { h -> h.matches(Regex("[0-9a-f]{64}")) }
                                            ?: digest(source.open(item.node)).also { h -> hashCache.put(ck to h) }
                                    } else {
                                        digest(source.open(item.node))
                                    }
                                    Outgoing(item, Content(item.node.size, sha))
                                }
                            }
                            hashPool.invokeAll(tasks).map {
                                try { it.get() } catch (e: java.util.concurrent.ExecutionException) { throw (e.cause ?: e) }
                            }
                        } else {
                            stable.map {
                                check(gen == generation)
                                val token = source.changeToken(it.node)
                                val sha = if (token != null) {
                                    val ck = "v2." + hash(source.key + "|" + it.node.id + "|" + token)
                                    hashCache[ck].takeIf { h -> h.matches(Regex("[0-9a-f]{64}")) }
                                        ?: digest(source.open(it.node)).also { h -> hashCache.put(ck to h) }
                                } else {
                                    digest(source.open(it.node))
                                }
                                Outgoing(it, Content(it.node.size, sha))
                            }
                        }
                        val pin = settings["pin"]
                        val base = hash(pin + source.key)
                        fun receipt(f: Outgoing) = base + "." + hash(f.item.path)
                        var currentSelection = settings["lastDestination"]
                        val unstableCount = files.size - stable.size
                        val unconfirmed = batch.filterTo(LinkedHashSet()) { receipts[receipt(it)] != currentSelection + it.content.sha }
                        val deliveredInSync = HashSet<Outgoing>()
                        pending = unstableCount + unconfirmed.size
                        check(pin.isNotEmpty()) { "Scan the Hub pairing QR" }
                        check(online()) { "Waiting for local Wi-Fi" }
                        check(isCurrentNetworkTrusted()) { "Waiting for trusted home Wi-Fi" }
                        if (stable.isNotEmpty() || files.isEmpty()) {
                            val receiptBatch = mutableListOf<Pair<String, String>>()
                            var savedSelection = currentSelection
                            fun flushReceipts() {
                                if (receiptBatch.isNotEmpty()) {
                                    receipts.put(*receiptBatch.toTypedArray())
                                    receiptBatch.clear()
                                }
                            }
                            val stats = try {
                                sync(
                                    source, batch, Link(pin, settings["token"], settings["address"], hubName),
                                    { settings.put("address" to it) },
                                    { if (gen == generation) message = it },
                                    { f, marker ->
                                        val value = marker + f.content.sha
                                        if (receipts[receipt(f)] != value) {
                                            receiptBatch.add(receipt(f) to value)
                                            if (receiptBatch.size >= 25) flushReceipts()
                                        }
                                        ledger.markTransferCompleted(
                                            destinationId = cloudManager.destinationId,
                                            sha256 = f.content.sha,
                                            filename = f.item.node.name,
                                            sizeBytes = f.content.size,
                                            sourceDeviceId = device,
                                            sourceFolder = f.item.path.substringBeforeLast('/', ""),
                                            sourceFileId = f.item.node.id,
                                            stagingPath = "",
                                            modifiedTimestamp = f.item.node.modified,
                                            mediaIndexed = false,
                                            cloudStatus = CloudBackupStatus.UNKNOWN
                                        )
                                        if (marker != savedSelection) {
                                            savedSelection = marker
                                            settings.put("lastDestination" to marker)
                                        }
                                        deliveredInSync.add(f)
                                        if (marker != currentSelection) {
                                            currentSelection = marker
                                            unconfirmed.clear()
                                            batch.filterTo(unconfirmed) { it !in deliveredInSync && receipts[receipt(it)] != marker + it.content.sha }
                                        } else {
                                            unconfirmed.remove(f)
                                        }
                                        if (gen == generation) pending = unstableCount + unconfirmed.size
                                    },
                                    { gen == generation },
                                    { activeWire = it },
                                    { if (gen == generation) transfer = it },
                                    { if (gen == generation) recordEvent(it) }
                                )
                            } finally {
                                runCatching { flushReceipts() }
                                if (gen == generation) transfer = TransferProgress()
                            }
                            lastSyncAt = System.currentTimeMillis()
                            settings.put("lastSyncAt" to lastSyncAt.toString())
                            lastScan = "Uploaded " + stats.uploaded + " · " + stats.bytes + " bytes · already present " + stats.present
                            if (stats.present > 0) ledger.recordDuplicateSkipped(stats.present)
                            if (stats.uploaded > 0) {
                                logs.info("SYNC", "Uploaded ${stats.uploaded} file(s), ${formatBytes(stats.bytes)}, skipped ${stats.present}")
                                recordEvent(TransferEvent(
                                    System.currentTimeMillis(),
                                    "Scan complete · ${stats.uploaded} uploaded",
                                    "${formatBytes(stats.bytes)} sent · ${stats.present} already backed up",
                                    true
                                ))
                            }
                            message = if (pending > 0) "Waiting for files to finish writing" else "Watching for new media"
                            seenError = ""; lastError = ""
                            backoff.reset()
                        } else message = "Waiting for files to finish writing"
                    }
                    delay = if (receiving || (previous.isNotEmpty() && pending > 0)) 3000L else 15000L
                } catch (_: InterruptedException) {
                    return@thread
                } catch (e: Exception) {
                    if (gen != generation) return@thread
                    if (receiving) synchronized(this) { if (generation == gen) { hub?.close(); hub = null } }
                    transfer = TransferProgress()
                    val nextMsg = when (e) {
                        is SecurityException -> "Folder permission lost. Select the folder again."
                        is java.net.SocketException, is java.net.SocketTimeoutException -> "Waiting for paired Hub on Wi-Fi"
                        else -> e.message ?: "Transfer paused"
                    }
                    message = nextMsg
                    lastError = nextMsg
                    if (nextMsg != seenError) {
                        seenError = nextMsg
                        logs.warn("ENGINE", nextMsg)
                        recordEvent(TransferEvent(System.currentTimeMillis(), "Paused", nextMsg, false))
                    }
                    delay = backoff.nextDelayMs()
                }
                try { wakeSignal.tryAcquire(delay, java.util.concurrent.TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { return@thread }
            }
        }
    }
}
