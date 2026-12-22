package dev.lantern.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap

enum class CleanupSchedule(val label: String, val intervalMs: Long) {
    EVERY_1H("Every 1 hour", 1L * 60 * 60 * 1000),
    EVERY_3H("Every 3 hours", 3L * 60 * 60 * 1000),
    EVERY_5H("Every 5 hours", 5L * 60 * 60 * 1000),
    EVERY_6H("Every 6 hours", 6L * 60 * 60 * 1000),
    EVERY_12H("Every 12 hours", 12L * 60 * 60 * 1000),
    NIGHTLY("Every night", 24L * 60 * 60 * 1000),
    CUSTOM("Custom interval", 5L * 60 * 60 * 1000),
    MANUAL("Manual only", 0L),
    DISABLED("Disabled", -1L);

    companion object {
        fun fromKey(key: String): CleanupSchedule =
            entries.firstOrNull { it.name.equals(key, ignoreCase = true) } ?: EVERY_5H
    }
}

enum class StoragePressure { NORMAL, LOW, CRITICAL }

data class StorageSnapshot(
    val totalBytes: Long = 0L,
    val usedBytes: Long = 0L,
    val availableBytes: Long = 0L,
    val reservedBytes: Long = 0L,
    val pendingBackupBytes: Long = 0L,
    val cleanupEligibleBytes: Long = 0L,
    val estimatedRemainingCapacityBytes: Long = 0L,
    val pressure: StoragePressure = StoragePressure.NORMAL
)

data class StoragePolicy(
    val minReserveBytes: Long = 5L * 1024 * 1024 * 1024, // 5 GB
    val minReservePercent: Double = 0.10,                 // 10%
    val protectedStorageMode: Boolean = true
) {
    fun requiredReserveFor(totalBytes: Long): Long {
        if (totalBytes <= 0L) return minReserveBytes
        val pctBytes = (totalBytes * minReservePercent).toLong()
        return maxOf(minReserveBytes, pctBytes)
    }
}

data class CleanupHistoryEvent(
    val timestamp: Long,
    val filesDeleted: Int,
    val bytesReclaimed: Long,
    val filesSkipped: Int,
    val reason: String,
    val dryRun: Boolean = false
)

data class CleanupReport(
    val deleted: Int,
    val skipped: Int,
    val bytesReclaimed: Long,
    val blockedReason: String = "",
    val skipReasons: Map<String, Int> = emptyMap()
)

sealed class CleanupDecision {
    object Delete : CleanupDecision()
    data class Preserve(val reason: String) : CleanupDecision()
}

/**
 * Evaluates all 9 mandatory safety rules before any local staging copy may be deleted.
 */
object CleanupEligibilityEvaluator {
    fun evaluate(
        record: BackupRecord,
        destinationId: String,
        stagingRoot: File,
        localFile: File?,
        activeTransfers: Set<String>,
        policyAllowsDeletion: Boolean,
        automaticVerificationAvailable: Boolean,
        computeSha256: (File) -> String = { f -> f.inputStream().use { digest(it) } }
    ): CleanupDecision {
        // Rule 9: Configured cleanup policy permits deletion
        if (!policyAllowsDeletion) return CleanupDecision.Preserve("Cleanup policy disabled")

        // Rule 8: Not protected by the user
        if (record.isProtected || record.cleanupStatus == CleanupStatus.PROTECTED) {
            return CleanupDecision.Preserve("File is protected by user")
        }

        // Rule 2: Local transfer completed successfully
        if (record.transferCompletedAt <= 0L) {
            return CleanupDecision.Preserve("Local transfer not completed")
        }

        // Rule 3: File integrity verified
        if (record.integrityStatus != IntegrityStatus.VERIFIED) {
            return CleanupDecision.Preserve("Local integrity not verified")
        }

        // Rule 4: Reliable cloud backup confirmation exists for this exact destination & content
        if (!automaticVerificationAvailable && !record.cloudVerificationMethod.startsWith("user-assisted:")) {
            return CleanupDecision.Preserve("Cloud verification unavailable for automatic cleanup")
        }
        if (!record.isCloudConfirmedFor(destinationId)) {
            return CleanupDecision.Preserve("No verified cloud confirmation for destination '$destinationId'")
        }

        // Rule 5: Permanent backup record committed (record must have valid id, sha, timestamps)
        if (record.id.isBlank() || record.cloudVerifiedAt <= 0L) {
            return CleanupDecision.Preserve("Permanent backup record incomplete")
        }

        // Already deleted -> idempotent skip
        if (record.cleanupStatus == CleanupStatus.DELETED || localFile == null || !localFile.exists()) {
            return CleanupDecision.Preserve("Local staging copy already removed")
        }

        // Rule 1: Must belong strictly inside Lantern's managed staging directory
        val rootNorm = stagingRoot.toPath().toAbsolutePath().normalize()
        val fileNorm = localFile.toPath().toAbsolutePath().normalize()
        if (!fileNorm.startsWith(rootNorm) || fileNorm == rootNorm) {
            return CleanupDecision.Preserve("File is outside Lantern managed staging directory")
        }

        // Rule 7: Not actively being written or transferred
        if (record.localStagingPath in activeTransfers || fileNorm.toString() in activeTransfers || localFile.name.endsWith(".part")) {
            return CleanupDecision.Preserve("File is currently active or partial")
        }

        // Rule 6: Current local file still matches the verified content (size + SHA-256)
        if (!localFile.isFile) return CleanupDecision.Preserve("Path is not a regular file")
        if (localFile.length() != record.sizeBytes) {
            return CleanupDecision.Preserve("Local file size changed after verification")
        }
        val actualSha = runCatching { computeSha256(localFile) }.getOrNull()
            ?: return CleanupDecision.Preserve("Unable to re-verify local file hash")
        if (actualSha != record.sha256) {
            return CleanupDecision.Preserve("Local file content modified after verification")
        }

        return CleanupDecision.Delete
    }
}

/**
 * Monitors Hub storage capacity, reserve thresholds, and incoming transfer headroom.
 */
class StorageManager(
    private val settings: Book,
    private val ledger: LedgerStore,
    private val cloudManager: CloudVerificationManager,
    private val spaceProvider: (File) -> Pair<Long, Long> = { f ->
        val total = f.totalSpace.coerceAtLeast(0L)
        val usable = f.usableSpace.coerceAtLeast(0L)
        total to usable
    }
) {
    fun policy(): StoragePolicy {
        val minGb = settings["reserveGb"].toLongOrNull()?.coerceAtLeast(1L) ?: 5L
        val minPct = settings["reservePercent"].toDoubleOrNull()?.coerceIn(0.02, 0.50) ?: 0.10
        val protectedMode = settings["protectedStorageMode"].ifEmpty { "yes" } == "yes" ||
            !cloudManager.automaticCleanupPermitted
        return StoragePolicy(minGb * 1024L * 1024L * 1024L, minPct, protectedMode)
    }

    fun snapshot(stagingDir: File): StorageSnapshot {
        val (total, usable) = runCatching { spaceProvider(stagingDir) }.getOrDefault(0L to 0L)
        val used = (total - usable).coerceAtLeast(0L)
        val reserved = policy().requiredReserveFor(total)
        val lStats = ledger.stats(cloudManager.destinationId)
        val remaining = (usable - reserved).coerceAtLeast(0L)
        val pressure = when {
            total <= 0L -> StoragePressure.NORMAL
            usable < reserved / 2 -> StoragePressure.CRITICAL
            usable < reserved -> StoragePressure.LOW
            else -> StoragePressure.NORMAL
        }
        return StorageSnapshot(
            totalBytes = total,
            usedBytes = used,
            availableBytes = usable,
            reservedBytes = reserved,
            pendingBackupBytes = lStats.pendingBackupBytes,
            cleanupEligibleBytes = lStats.cleanupEligibleBytes,
            estimatedRemainingCapacityBytes = remaining,
            pressure = pressure
        )
    }

    fun canAcceptBytes(stagingDir: File, incomingBytes: Long): Boolean {
        val snap = snapshot(stagingDir)
        if (snap.totalBytes <= 0L) return true
        return (snap.availableBytes - incomingBytes) >= snap.reservedBytes
    }
}

/**
 * Idempotent, crash-safe local staging cleanup engine.
 * Keeps a pending-delete journal so interrupted cleanups reconcile safely on restart.
 */
class CleanupEngine(
    private val settings: Book,
    private val journal: Book,
    private val ledger: LedgerStore,
    private val cloudManager: CloudVerificationManager,
    private val logs: DiagnosticLog? = null
) {
    private val activeTransfers = ConcurrentHashMap.newKeySet<String>()
    private val historyLock = Any()
    @Volatile var history: List<CleanupHistoryEvent> = emptyList()
        private set
    @Volatile var lastCleanupAt: Long
        get() = settings["lastCleanupAt"].toLongOrNull() ?: 0L
        private set(value) { settings.put("lastCleanupAt" to value.toString()) }

    fun markActive(path: String) { if (path.isNotEmpty()) activeTransfers.add(path) }
    fun unmarkActive(path: String) { activeTransfers.remove(path) }

    fun schedule(): CleanupSchedule = CleanupSchedule.fromKey(settings["cleanupSchedule"].ifEmpty { CleanupSchedule.EVERY_5H.name })

    fun setSchedule(schedule: CleanupSchedule, customHours: Int = 5) {
        settings.put(
            "cleanupSchedule" to schedule.name,
            "cleanupCustomHours" to customHours.coerceIn(1, 168).toString()
        )
    }

    fun nextCheckAt(): Long {
        val s = schedule()
        if (s == CleanupSchedule.DISABLED || s == CleanupSchedule.MANUAL) return 0L
        val interval = if (s == CleanupSchedule.CUSTOM) {
            (settings["cleanupCustomHours"].toLongOrNull() ?: 5L).coerceIn(1L, 168L) * 3_600_000L
        } else s.intervalMs
        val base = if (lastCleanupAt > 0L) lastCleanupAt else System.currentTimeMillis()
        return base + interval
    }

    /** Reconcile any crash-interrupted cleanup entries left in the journal. */
    fun reconcileInterruptedCleanup(stagingRoot: File) {
        val pending = journal.entries("cleanup.pending.")
        if (pending.isEmpty()) return
        val destId = cloudManager.destinationId
        for ((key, value) in pending) {
            val sha = value.substringBefore('|')
            val path = value.substringAfter('|', "")
            val f = if (path.isNotEmpty()) File(path) else null
            if (f == null || !f.exists()) {
                // File was already removed before crash; safely commit ledger state.
                ledger.markLocalCopyDeleted(destId, sha)
                logs?.info("CLEANUP", "Reconciled interrupted cleanup for $sha (local copy already removed)")
            } else if (f.toPath().toAbsolutePath().normalize().startsWith(stagingRoot.toPath().toAbsolutePath().normalize())) {
                // File still exists: leave it intact for next safe evaluation.
                logs?.info("CLEANUP", "Reconciled interrupted cleanup for $sha (local copy retained safely)")
            }
            journal.put(key to "")
        }
    }

    /**
     * Execute safe cleanup over all eligible records in the managed staging root.
     * NEVER touches original sender files, cloud copies, or unverified files.
     */
    fun runCleanup(stagingRoot: File, dryRun: Boolean = false, forceManual: Boolean = false): CleanupReport {
        reconcileInterruptedCleanup(stagingRoot)
        val sched = schedule()
        val policyAllows = when {
            sched == CleanupSchedule.DISABLED -> false
            sched == CleanupSchedule.MANUAL && !forceManual -> false
            else -> true
        }
        val destId = cloudManager.destinationId
        if (!policyAllows) {
            val reason = "Cleanup schedule is ${sched.label}"
            recordHistory(0, 0L, 0, reason, dryRun)
            return CleanupReport(0, 0, 0L, reason)
        }

        val autoVerify = cloudManager.automaticCleanupPermitted
        val skipReasons = LinkedHashMap<String, Int>()
        var deleted = 0
        var skipped = 0
        var reclaimed = 0L

        for (rec in ledger.allRecords()) {
            if (rec.cloudDestinationId != destId) continue
            if (rec.cleanupStatus == CleanupStatus.DELETED) continue
            val localFile = rec.localStagingPath.takeIf { it.isNotEmpty() }?.let { File(it) }
            val decision = CleanupEligibilityEvaluator.evaluate(
                record = rec,
                destinationId = destId,
                stagingRoot = stagingRoot,
                localFile = localFile,
                activeTransfers = activeTransfers,
                policyAllowsDeletion = true,
                automaticVerificationAvailable = autoVerify
            )
            when (decision) {
                is CleanupDecision.Preserve -> {
                    skipped++
                    skipReasons[decision.reason] = (skipReasons[decision.reason] ?: 0) + 1
                }
                CleanupDecision.Delete -> {
                    if (dryRun) {
                        deleted++
                        reclaimed += rec.sizeBytes
                    } else {
                        val f = localFile!!
                        val jKey = "cleanup.pending.${rec.sha256}"
                        journal.put(jKey to "${rec.sha256}|${f.absolutePath}")
                        val removed = runCatching { f.delete() }.getOrDefault(false)
                        if (removed || !f.exists()) {
                            ledger.markLocalCopyDeleted(destId, rec.sha256)
                            journal.put(jKey to "")
                            deleted++
                            reclaimed += rec.sizeBytes
                            logs?.info("CLEANUP", "Removed verified staging copy: ${rec.originalFilename} (${formatBytes(rec.sizeBytes)})")
                        } else {
                            journal.put(jKey to "")
                            skipped++
                            val r = "Filesystem refused deletion"
                            skipReasons[r] = (skipReasons[r] ?: 0) + 1
                        }
                    }
                }
            }
        }

        if (!dryRun) lastCleanupAt = System.currentTimeMillis()
        val summary = if (deleted > 0) "Cleaned $deleted file(s), reclaimed ${formatBytes(reclaimed)}"
            else if (!autoVerify) "Protected mode: cloud verification unavailable ($skipped retained)"
            else "No eligible files to clean ($skipped retained)"
        recordHistory(deleted, reclaimed, skipped, summary, dryRun)
        return CleanupReport(deleted, skipped, reclaimed, if (!autoVerify && deleted == 0) cloudManager.limitationMessage else "", skipReasons)
    }

    private fun recordHistory(deleted: Int, reclaimed: Long, skipped: Int, reason: String, dryRun: Boolean) {
        synchronized(historyLock) {
            history = (listOf(CleanupHistoryEvent(System.currentTimeMillis(), deleted, reclaimed, skipped, reason, dryRun)) + history).take(100)
        }
    }
}
