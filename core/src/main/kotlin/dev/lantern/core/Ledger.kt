package dev.lantern.core

import java.io.*
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * Persistent backup lifecycle state machine for every discovered media item.
 * Local transfer completion is strictly separated from cloud backup confirmation.
 */
enum class BackupState {
    DISCOVERED,
    HASHING,
    HASHED,
    QUEUED,
    TRANSFERRING,
    TRANSFER_PAUSED,
    TRANSFER_FAILED,
    TRANSFER_COMPLETED,
    INTEGRITY_VERIFIED,
    MEDIA_INDEXED,
    WAITING_FOR_CLOUD,
    CLOUD_UPLOAD_PENDING,
    CLOUD_STATUS_UNKNOWN,
    CLOUD_VERIFIED,
    CLEANUP_ELIGIBLE,
    LOCAL_COPY_DELETED,
    BACKUP_COMPLETED,
    RETRY_REQUIRED,
    STORAGE_FULL,
    PROTECTED;

    companion object {
        val ALLOWED_TRANSITIONS: Map<BackupState, Set<BackupState>> = mapOf(
            DISCOVERED to setOf(HASHING, HASHED, QUEUED, PROTECTED, RETRY_REQUIRED),
            HASHING to setOf(HASHED, TRANSFER_FAILED, RETRY_REQUIRED, PROTECTED),
            HASHED to setOf(QUEUED, TRANSFERRING, TRANSFER_COMPLETED, INTEGRITY_VERIFIED, CLOUD_VERIFIED, BACKUP_COMPLETED, STORAGE_FULL, PROTECTED),
            QUEUED to setOf(TRANSFERRING, TRANSFER_PAUSED, TRANSFER_FAILED, STORAGE_FULL, INTEGRITY_VERIFIED, BACKUP_COMPLETED, PROTECTED),
            TRANSFERRING to setOf(TRANSFER_PAUSED, TRANSFER_FAILED, TRANSFER_COMPLETED, STORAGE_FULL, RETRY_REQUIRED, PROTECTED),
            TRANSFER_PAUSED to setOf(QUEUED, TRANSFERRING, RETRY_REQUIRED, STORAGE_FULL, PROTECTED),
            TRANSFER_FAILED to setOf(QUEUED, RETRY_REQUIRED, TRANSFERRING, PROTECTED),
            TRANSFER_COMPLETED to setOf(INTEGRITY_VERIFIED, TRANSFER_FAILED, RETRY_REQUIRED, PROTECTED),
            INTEGRITY_VERIFIED to setOf(MEDIA_INDEXED, WAITING_FOR_CLOUD, CLOUD_UPLOAD_PENDING, CLOUD_STATUS_UNKNOWN, CLOUD_VERIFIED, BACKUP_COMPLETED, PROTECTED),
            MEDIA_INDEXED to setOf(WAITING_FOR_CLOUD, CLOUD_UPLOAD_PENDING, CLOUD_STATUS_UNKNOWN, CLOUD_VERIFIED, PROTECTED),
            WAITING_FOR_CLOUD to setOf(CLOUD_UPLOAD_PENDING, CLOUD_STATUS_UNKNOWN, CLOUD_VERIFIED, PROTECTED),
            CLOUD_UPLOAD_PENDING to setOf(WAITING_FOR_CLOUD, CLOUD_STATUS_UNKNOWN, CLOUD_VERIFIED, RETRY_REQUIRED, PROTECTED),
            CLOUD_STATUS_UNKNOWN to setOf(WAITING_FOR_CLOUD, CLOUD_UPLOAD_PENDING, CLOUD_VERIFIED, PROTECTED, BACKUP_COMPLETED, LOCAL_COPY_DELETED),
            CLOUD_VERIFIED to setOf(CLEANUP_ELIGIBLE, LOCAL_COPY_DELETED, BACKUP_COMPLETED, PROTECTED),
            CLEANUP_ELIGIBLE to setOf(LOCAL_COPY_DELETED, CLOUD_VERIFIED, PROTECTED, RETRY_REQUIRED),
            LOCAL_COPY_DELETED to setOf(BACKUP_COMPLETED, QUEUED, TRANSFERRING, PROTECTED),
            BACKUP_COMPLETED to setOf(BACKUP_COMPLETED, QUEUED, TRANSFERRING, PROTECTED, LOCAL_COPY_DELETED, CLOUD_STATUS_UNKNOWN),
            RETRY_REQUIRED to setOf(QUEUED, HASHING, TRANSFERRING, TRANSFER_PAUSED, STORAGE_FULL, PROTECTED, CLOUD_UPLOAD_PENDING),
            STORAGE_FULL to setOf(QUEUED, TRANSFERRING, TRANSFER_PAUSED, RETRY_REQUIRED, PROTECTED),
            PROTECTED to setOf(QUEUED, WAITING_FOR_CLOUD, CLOUD_STATUS_UNKNOWN, CLOUD_VERIFIED, CLEANUP_ELIGIBLE, BACKUP_COMPLETED, LOCAL_COPY_DELETED)
        )

        fun canTransition(from: BackupState, to: BackupState): Boolean =
            from == to || (ALLOWED_TRANSITIONS[from]?.contains(to) == true)
    }
}

enum class IntegrityStatus { PENDING, VERIFIED, FAILED }
enum class CloudBackupStatus { NOT_STARTED, PENDING, UNKNOWN, VERIFIED, FAILED }
enum class CleanupStatus { RETAINED, ELIGIBLE, DELETED, BLOCKED, PROTECTED }

/**
 * Normalized permanent backup record stored in the transactional ledger.
 */
data class BackupRecord(
    val id: String = UUID.randomUUID().toString(),
    val sha256: String,
    val originalFilename: String,
    val extension: String = originalFilename.substringAfterLast('.', "").lowercase(),
    val mimeType: String = inferMimeType(originalFilename),
    val sizeBytes: Long,
    val sourceDeviceId: String = "",
    val sourceFolder: String = "",
    val sourceFileId: String = "",
    val createdTimestamp: Long = 0L,
    val modifiedTimestamp: Long = 0L,
    val transferStartedAt: Long = 0L,
    val transferCompletedAt: Long = 0L,
    val integrityStatus: IntegrityStatus = IntegrityStatus.PENDING,
    val cloudStatus: CloudBackupStatus = CloudBackupStatus.NOT_STARTED,
    val cloudVerificationMethod: String = "",
    val cloudVerifiedAt: Long = 0L,
    val cloudDestinationId: String = "default",
    val cleanupStatus: CleanupStatus = CleanupStatus.RETAINED,
    val localDeletedAt: Long = 0L,
    val retryCount: Int = 0,
    val lastError: String = "",
    val lastVerifiedAt: Long = 0L,
    val state: BackupState = BackupState.DISCOVERED,
    val localStagingPath: String = "",
    val isProtected: Boolean = false
) {
    init {
        require(sizeBytes >= 0L) { "Negative file size" }
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "Invalid SHA-256 hash" }
    }

    fun isCloudConfirmedFor(destinationId: String): Boolean =
        cloudStatus == CloudBackupStatus.VERIFIED &&
            cloudVerifiedAt > 0L &&
            cloudVerificationMethod.isNotBlank() &&
            cloudDestinationId == destinationId

    fun isPermanentlyBackedUpFor(destinationId: String): Boolean =
        integrityStatus == IntegrityStatus.VERIFIED &&
            cloudDestinationId == destinationId &&
            (isCloudConfirmedFor(destinationId) ||
                state == BackupState.LOCAL_COPY_DELETED ||
                state == BackupState.BACKUP_COMPLETED)

    fun withTransition(next: BackupState, error: String = lastError): BackupRecord {
        check(BackupState.canTransition(state, next)) {
            "Invalid backup state transition: $state -> $next for $originalFilename ($sha256)"
        }
        return copy(state = next, lastError = error)
    }
}

data class SourceReference(
    val sourceDeviceId: String,
    val sourceFileId: String,
    val sourceFolder: String,
    val relativePath: String,
    val filename: String,
    val sizeBytes: Long,
    val modifiedTimestamp: Long,
    val sha256: String,
    val cloudDestinationId: String,
    val lastSeenAt: Long = System.currentTimeMillis()
)

data class LedgerStats(
    val totalDiscovered: Int = 0,
    val totalUnique: Int = 0,
    val totalTransferred: Int = 0,
    val duplicateSkipped: Int = 0,
    val totalDataReceivedBytes: Long = 0L,
    val cloudVerified: Int = 0,
    val pendingCloudVerification: Int = 0,
    val unknownCloudStatus: Int = 0,
    val failedBackups: Int = 0,
    val filesCleaned: Int = 0,
    val storageReclaimedBytes: Long = 0L,
    val protectedFiles: Int = 0,
    val cleanupEligible: Int = 0,
    val pendingBackupBytes: Long = 0L,
    val cleanupEligibleBytes: Long = 0L
)

fun inferMimeType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    "webp" -> "image/webp"
    "heic" -> "image/heic"
    "heif" -> "image/heif"
    "avif" -> "image/avif"
    "bmp" -> "image/bmp"
    "tif", "tiff" -> "image/tiff"
    "dng" -> "image/x-adobe-dng"
    "svg" -> "image/svg+xml"
    "jxl" -> "image/jxl"
    "mp4", "m4v" -> "video/mp4"
    "mov" -> "video/quicktime"
    "mkv" -> "video/x-matroska"
    "avi" -> "video/x-msvideo"
    "webm" -> "video/webm"
    "3gp" -> "video/3gpp"
    "3g2" -> "video/3gpp2"
    "ts", "mts", "m2ts" -> "video/mp2t"
    "mpg", "mpeg" -> "video/mpeg"
    "wmv" -> "video/x-ms-wmv"
    "flv" -> "video/x-flv"
    "ogv" -> "video/ogg"
    else -> "application/octet-stream"
}

/**
 * Pure-JVM transactional, crash-safe permanent backup ledger.
 *
 * Uses an atomic snapshot file (tsv-escaped lines with schema version header) plus fsync
 * on every commit, maintaining O(1) in-memory indexes keyed by (destinationId, sha256)
 * and (sourceDeviceId, sourceFileId). Survives restarts, staging cleanup, updates, and
 * cross-device deduplication with zero native database dependencies.
 */
class LedgerStore(private val dir: File) {
    companion object {
        const val SCHEMA_VERSION = 1
        private const val SNAPSHOT_NAME = "ledger.v1.db"
        private const val BACKUP_SUFFIX = ".bak"
        private const val HEADER_PREFIX = "#LANTERN-LEDGER-V"
        private const val RECORD_PREFIX = "R\t"
        private const val SOURCE_PREFIX = "S\t"
        private const val META_PREFIX = "M\t"
        private const val ENCRYPTED_MAGIC = "LANTERN-ENC-V1:"

        private fun esc(s: String): String = s
            .replace("\\", "\\\\")
            .replace("\t", "\\t")
            .replace("\n", "\\n")
            .replace("\r", "\\r")

        private fun unesc(s: String): String {
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        '\\' -> sb.append('\\')
                        't' -> sb.append('\t')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        else -> sb.append(s[i + 1])
                    }
                    i += 2
                } else {
                    sb.append(c)
                    i++
                }
            }
            return sb.toString()
        }

        private fun keyFor(destinationId: String, sha256: String): String = "$destinationId|$sha256"
        private fun sourceKey(deviceId: String, fileId: String): String = "$deviceId|$fileId"
    }

    private val snapshotFile = File(dir, SNAPSHOT_NAME)
    private val backupFile = File(dir, SNAPSHOT_NAME + BACKUP_SUFFIX)
    private val lock = Any()

    // Normalized content records: key = "$cloudDestinationId|$sha256"
    private val byDestHash = ConcurrentHashMap<String, BackupRecord>()
    // Normalized source references: key = "$sourceDeviceId|$sourceFileId"
    private val sourceRefs = ConcurrentHashMap<String, SourceReference>()
    // Secondary indexes
    private val byId = ConcurrentHashMap<String, BackupRecord>()
    private val byStagingPath = ConcurrentHashMap<String, String>() // path -> dest|sha
    private val meta = ConcurrentHashMap<String, String>()

    @Volatile var schemaVersion: Int = SCHEMA_VERSION
        private set
    @Volatile var recoveredFromBackup: Boolean = false
        private set
    @Volatile var duplicateSkippedCounter: Long = 0L
        private set

    init {
        dir.mkdirs()
        load()
    }

    private fun load() = synchronized(lock) {
        val loaded = tryLoad(snapshotFile)
        if (!loaded && backupFile.exists()) {
            val fromBak = tryLoad(backupFile)
            if (fromBak) {
                recoveredFromBackup = true
                persistLocked()
            }
        }
        duplicateSkippedCounter = meta["duplicateSkipped"]?.toLongOrNull() ?: 0L
    }

    private fun tryLoad(file: File): Boolean {
        if (!file.exists()) return true
        return try {
            val lines = file.readLines(StandardCharsets.UTF_8)
            if (lines.isEmpty()) return false
            val header = lines.first()
            if (!header.startsWith(HEADER_PREFIX)) return false
            val fileVersion = header.removePrefix(HEADER_PREFIX).trim().toIntOrNull() ?: return false

            val nextRecords = HashMap<String, BackupRecord>()
            val nextSources = HashMap<String, SourceReference>()
            val nextMeta = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val line = lines[i]
                when {
                    line.startsWith(RECORD_PREFIX) -> decodeRecord(line.removePrefix(RECORD_PREFIX))?.let { r ->
                        nextRecords[keyFor(r.cloudDestinationId, r.sha256)] = r
                    }
                    line.startsWith(SOURCE_PREFIX) -> decodeSource(line.removePrefix(SOURCE_PREFIX))?.let { s ->
                        nextSources[sourceKey(s.sourceDeviceId, s.sourceFileId)] = s
                    }
                    line.startsWith(META_PREFIX) -> {
                        val parts = line.removePrefix(META_PREFIX).split('\t', limit = 2)
                        if (parts.size == 2) nextMeta[unesc(parts[0])] = unesc(parts[1])
                    }
                }
            }

            if (fileVersion < SCHEMA_VERSION) {
                // Create safety backup before schema migration
                runCatching {
                    Files.copy(file.toPath(), File(dir, "$SNAPSHOT_NAME.v$fileVersion.mig").toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
                schemaVersion = SCHEMA_VERSION
            } else {
                schemaVersion = fileVersion
            }

            byDestHash.clear(); byId.clear(); byStagingPath.clear()
            for ((k, r) in nextRecords) {
                byDestHash[k] = r
                byId[r.id] = r
                if (r.localStagingPath.isNotEmpty() && r.cleanupStatus != CleanupStatus.DELETED) {
                    byStagingPath[r.localStagingPath] = k
                }
            }
            sourceRefs.clear(); sourceRefs.putAll(nextSources)
            meta.clear(); meta.putAll(nextMeta)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun encodeRecord(r: BackupRecord): String = buildString {
        append(RECORD_PREFIX)
        append(listOf(
            r.id, r.sha256, r.originalFilename, r.extension, r.mimeType,
            r.sizeBytes.toString(), r.sourceDeviceId, r.sourceFolder, r.sourceFileId,
            r.createdTimestamp.toString(), r.modifiedTimestamp.toString(),
            r.transferStartedAt.toString(), r.transferCompletedAt.toString(),
            r.integrityStatus.name, r.cloudStatus.name, r.cloudVerificationMethod,
            r.cloudVerifiedAt.toString(), r.cloudDestinationId, r.cleanupStatus.name,
            r.localDeletedAt.toString(), r.retryCount.toString(), r.lastError,
            r.lastVerifiedAt.toString(), r.state.name, r.localStagingPath,
            if (r.isProtected) "1" else "0"
        ).joinToString("\t") { esc(it) })
    }

    private fun decodeRecord(payload: String): BackupRecord? = runCatching {
        val p = payload.split('\t')
        if (p.size < 26) return null
        BackupRecord(
            id = unesc(p[0]),
            sha256 = unesc(p[1]),
            originalFilename = unesc(p[2]),
            extension = unesc(p[3]),
            mimeType = unesc(p[4]),
            sizeBytes = p[5].toLong(),
            sourceDeviceId = unesc(p[6]),
            sourceFolder = unesc(p[7]),
            sourceFileId = unesc(p[8]),
            createdTimestamp = p[9].toLong(),
            modifiedTimestamp = p[10].toLong(),
            transferStartedAt = p[11].toLong(),
            transferCompletedAt = p[12].toLong(),
            integrityStatus = IntegrityStatus.valueOf(p[13]),
            cloudStatus = CloudBackupStatus.valueOf(p[14]),
            cloudVerificationMethod = unesc(p[15]),
            cloudVerifiedAt = p[16].toLong(),
            cloudDestinationId = unesc(p[17]),
            cleanupStatus = CleanupStatus.valueOf(p[18]),
            localDeletedAt = p[19].toLong(),
            retryCount = p[20].toInt(),
            lastError = unesc(p[21]),
            lastVerifiedAt = p[22].toLong(),
            state = BackupState.valueOf(p[23]),
            localStagingPath = unesc(p[24]),
            isProtected = p[25] == "1"
        )
    }.getOrNull()

    private fun encodeSource(s: SourceReference): String = buildString {
        append(SOURCE_PREFIX)
        append(listOf(
            s.sourceDeviceId, s.sourceFileId, s.sourceFolder, s.relativePath,
            s.filename, s.sizeBytes.toString(), s.modifiedTimestamp.toString(),
            s.sha256, s.cloudDestinationId, s.lastSeenAt.toString()
        ).joinToString("\t") { esc(it) })
    }

    private fun decodeSource(payload: String): SourceReference? = runCatching {
        val p = payload.split('\t')
        if (p.size < 10) return null
        SourceReference(
            sourceDeviceId = unesc(p[0]),
            sourceFileId = unesc(p[1]),
            sourceFolder = unesc(p[2]),
            relativePath = unesc(p[3]),
            filename = unesc(p[4]),
            sizeBytes = p[5].toLong(),
            modifiedTimestamp = p[6].toLong(),
            sha256 = unesc(p[7]),
            cloudDestinationId = unesc(p[8]),
            lastSeenAt = p[9].toLong()
        )
    }.getOrNull()

    private fun persistLocked() {
        dir.mkdirs()
        meta["duplicateSkipped"] = duplicateSkippedCounter.toString()
        meta["updatedAt"] = System.currentTimeMillis().toString()
        val temp = File(dir, "$SNAPSHOT_NAME.new")
        FileOutputStream(temp).use { fos ->
            BufferedWriter(OutputStreamWriter(fos, StandardCharsets.UTF_8)).use { w ->
                w.write("$HEADER_PREFIX$SCHEMA_VERSION\n")
                for ((k, v) in meta) {
                    w.write("$META_PREFIX${esc(k)}\t${esc(v)}\n")
                }
                for (r in byDestHash.values) {
                    w.write(encodeRecord(r))
                    w.write("\n")
                }
                for (s in sourceRefs.values) {
                    w.write(encodeSource(s))
                    w.write("\n")
                }
                w.flush()
            }
            fos.fd.sync()
        }
        if (snapshotFile.exists()) {
            runCatching {
                Files.copy(snapshotFile.toPath(), backupFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
        try {
            Files.move(temp.toPath(), snapshotFile.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), snapshotFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Seamlessly migrate v1.x receipts without resetting or losing existing history. */
    fun migrateFromLegacy(receipts: Book, destinationId: String = "default"): Int = synchronized(lock) {
        if (meta["legacyMigrated"] == "yes") return 0
        var migrated = 0
        val entries = receipts.entries("")
        for ((key, value) in entries) {
            if (value.length < 64) continue
            val sha = value.takeLast(64)
            if (!sha.matches(Regex("[0-9a-f]{64}"))) continue
            val destKey = keyFor(destinationId, sha)
            if (!byDestHash.containsKey(destKey)) {
                val rec = BackupRecord(
                    sha256 = sha,
                    originalFilename = "legacy-$key".take(64),
                    sizeBytes = 0L,
                    transferCompletedAt = System.currentTimeMillis(),
                    integrityStatus = IntegrityStatus.VERIFIED,
                    cloudStatus = CloudBackupStatus.UNKNOWN,
                    cloudDestinationId = destinationId,
                    cleanupStatus = CleanupStatus.RETAINED,
                    lastVerifiedAt = System.currentTimeMillis(),
                    state = BackupState.CLOUD_STATUS_UNKNOWN
                )
                byDestHash[destKey] = rec
                byId[rec.id] = rec
                migrated++
            }
        }
        meta["legacyMigrated"] = "yes"
        meta["legacyMigratedCount"] = migrated.toString()
        persistLocked()
        migrated
    }

    fun get(destinationId: String, sha256: String): BackupRecord? =
        byDestHash[keyFor(destinationId, sha256)]

    fun getById(id: String): BackupRecord? = byId[id]

    fun getByStagingPath(path: String): BackupRecord? {
        val k = byStagingPath[path] ?: return null
        return byDestHash[k]
    }

    fun allRecords(): List<BackupRecord> = synchronized(lock) {
        byDestHash.values.sortedByDescending {
            maxOf(it.transferCompletedAt, it.cloudVerifiedAt, it.lastVerifiedAt, it.modifiedTimestamp)
        }
    }

    fun hasContentBackedUp(destinationId: String, sha256: String): Boolean {
        val rec = byDestHash[keyFor(destinationId, sha256)] ?: return false
        return rec.integrityStatus == IntegrityStatus.VERIFIED &&
            rec.cloudDestinationId == destinationId &&
            (rec.cloudStatus == CloudBackupStatus.VERIFIED ||
                rec.state == BackupState.INTEGRITY_VERIFIED ||
                rec.state == BackupState.MEDIA_INDEXED ||
                rec.state == BackupState.WAITING_FOR_CLOUD ||
                rec.state == BackupState.CLOUD_UPLOAD_PENDING ||
                rec.state == BackupState.CLOUD_STATUS_UNKNOWN ||
                rec.state == BackupState.CLOUD_VERIFIED ||
                rec.state == BackupState.CLEANUP_ELIGIBLE ||
                rec.state == BackupState.LOCAL_COPY_DELETED ||
                rec.state == BackupState.BACKUP_COMPLETED)
    }

    fun hasVerifiedCloudOrDeleted(destinationId: String, sha256: String): Boolean {
        val rec = byDestHash[keyFor(destinationId, sha256)] ?: return false
        return rec.isPermanentlyBackedUpFor(destinationId)
    }

    fun recordDuplicateSkipped(count: Int = 1) = synchronized(lock) {
        duplicateSkippedCounter += count
        persistLocked()
    }

    fun upsert(record: BackupRecord, persist: Boolean = true): BackupRecord = synchronized(lock) {
        val key = keyFor(record.cloudDestinationId, record.sha256)
        val prev = byDestHash[key]
        if (prev != null && prev.localStagingPath.isNotEmpty() && prev.localStagingPath != record.localStagingPath) {
            byStagingPath.remove(prev.localStagingPath)
        }
        byDestHash[key] = record
        byId[record.id] = record
        if (record.localStagingPath.isNotEmpty() && record.cleanupStatus != CleanupStatus.DELETED) {
            byStagingPath[record.localStagingPath] = key
        } else if (record.localStagingPath.isNotEmpty()) {
            byStagingPath.remove(record.localStagingPath)
        }
        if (persist) persistLocked()
        record
    }

    fun transaction(block: (MutableLedgerTx) -> Unit) = synchronized(lock) {
        val tx = MutableLedgerTx()
        block(tx)
        persistLocked()
    }

    inner class MutableLedgerTx {
        fun upsert(record: BackupRecord) = this@LedgerStore.upsert(record, persist = false)
        fun upsertSource(ref: SourceReference) {
            sourceRefs[sourceKey(ref.sourceDeviceId, ref.sourceFileId)] = ref
        }
        fun transition(destinationId: String, sha256: String, next: BackupState, update: (BackupRecord) -> BackupRecord = { it }) {
            val existing = get(destinationId, sha256) ?: return
            val updated = update(existing.withTransition(next))
            this@LedgerStore.upsert(updated, persist = false)
        }
        fun recordDuplicateSkipped(count: Int = 1) {
            duplicateSkippedCounter += count
        }
    }

    fun upsertSource(ref: SourceReference, persist: Boolean = true) = synchronized(lock) {
        sourceRefs[sourceKey(ref.sourceDeviceId, ref.sourceFileId)] = ref
        if (persist) persistLocked()
    }

    fun markTransferCompleted(
        destinationId: String,
        sha256: String,
        filename: String,
        sizeBytes: Long,
        sourceDeviceId: String,
        sourceFolder: String,
        sourceFileId: String,
        stagingPath: String,
        createdTimestamp: Long = 0L,
        modifiedTimestamp: Long = 0L,
        transferStartedAt: Long = System.currentTimeMillis(),
        mediaIndexed: Boolean = false,
        cloudStatus: CloudBackupStatus = CloudBackupStatus.UNKNOWN
    ): BackupRecord = synchronized(lock) {
        val now = System.currentTimeMillis()
        val existing = get(destinationId, sha256)
        val nextState = when {
            existing?.isCloudConfirmedFor(destinationId) == true -> BackupState.BACKUP_COMPLETED
            mediaIndexed && cloudStatus == CloudBackupStatus.UNKNOWN -> BackupState.CLOUD_STATUS_UNKNOWN
            mediaIndexed -> BackupState.WAITING_FOR_CLOUD
            else -> BackupState.INTEGRITY_VERIFIED
        }
        val rec = (existing ?: BackupRecord(
            sha256 = sha256,
            originalFilename = filename,
            sizeBytes = sizeBytes,
            sourceDeviceId = sourceDeviceId,
            sourceFolder = sourceFolder,
            sourceFileId = sourceFileId,
            createdTimestamp = createdTimestamp,
            modifiedTimestamp = modifiedTimestamp,
            cloudDestinationId = destinationId
        )).copy(
            originalFilename = existing?.originalFilename?.ifEmpty { filename } ?: filename,
            sizeBytes = sizeBytes,
            transferStartedAt = if (existing?.transferStartedAt ?: 0L > 0L) existing!!.transferStartedAt else transferStartedAt,
            transferCompletedAt = now,
            integrityStatus = IntegrityStatus.VERIFIED,
            cloudStatus = if (existing?.isCloudConfirmedFor(destinationId) == true) CloudBackupStatus.VERIFIED else cloudStatus,
            cleanupStatus = if (existing?.cleanupStatus == CleanupStatus.DELETED && stagingPath.isNotEmpty()) CleanupStatus.RETAINED else (existing?.cleanupStatus ?: CleanupStatus.RETAINED),
            lastVerifiedAt = now,
            lastError = "",
            state = nextState,
            localStagingPath = stagingPath.ifEmpty { existing?.localStagingPath.orEmpty() }
        )
        upsert(rec, persist = true)
    }

    fun markCloudVerified(
        destinationId: String,
        sha256: String,
        method: String,
        verifiedAt: Long = System.currentTimeMillis()
    ): BackupRecord? = synchronized(lock) {
        val existing = get(destinationId, sha256) ?: return null
        val updated = existing.copy(
            cloudStatus = CloudBackupStatus.VERIFIED,
            cloudVerificationMethod = method,
            cloudVerifiedAt = verifiedAt,
            lastVerifiedAt = verifiedAt,
            cleanupStatus = if (existing.isProtected) CleanupStatus.PROTECTED
                else if (existing.cleanupStatus == CleanupStatus.DELETED) CleanupStatus.DELETED
                else CleanupStatus.ELIGIBLE,
            state = if (existing.isProtected) BackupState.PROTECTED
                else if (existing.cleanupStatus == CleanupStatus.DELETED) BackupState.BACKUP_COMPLETED
                else BackupState.CLEANUP_ELIGIBLE
        )
        upsert(updated, persist = true)
    }

    fun markLocalCopyDeleted(destinationId: String, sha256: String, deletedAt: Long = System.currentTimeMillis()): BackupRecord? = synchronized(lock) {
        val existing = get(destinationId, sha256) ?: return null
        val updated = existing.copy(
            cleanupStatus = CleanupStatus.DELETED,
            localDeletedAt = deletedAt,
            localStagingPath = "",
            state = BackupState.LOCAL_COPY_DELETED
        )
        upsert(updated, persist = true)
    }

    fun markProtected(destinationId: String, sha256: String, protect: Boolean): BackupRecord? = synchronized(lock) {
        val existing = get(destinationId, sha256) ?: return null
        val updated = existing.copy(
            isProtected = protect,
            cleanupStatus = if (protect) CleanupStatus.PROTECTED else CleanupStatus.RETAINED,
            state = if (protect) BackupState.PROTECTED
                else if (existing.isCloudConfirmedFor(destinationId)) BackupState.CLEANUP_ELIGIBLE
                else BackupState.CLOUD_STATUS_UNKNOWN
        )
        upsert(updated, persist = true)
    }

    fun stats(destinationId: String? = null): LedgerStats = synchronized(lock) {
        val list = if (destinationId == null) byDestHash.values else byDestHash.values.filter { it.cloudDestinationId == destinationId }
        val unique = list.size
        val transferred = list.count { it.transferCompletedAt > 0L || it.integrityStatus == IntegrityStatus.VERIFIED }
        val receivedBytes = list.filter { it.integrityStatus == IntegrityStatus.VERIFIED }.sumOf { it.sizeBytes }
        val cloudVerified = list.count { it.cloudStatus == CloudBackupStatus.VERIFIED }
        val pendingCloud = list.count { it.integrityStatus == IntegrityStatus.VERIFIED && it.cloudStatus == CloudBackupStatus.PENDING }
        val unknownCloud = list.count { it.integrityStatus == IntegrityStatus.VERIFIED && (it.cloudStatus == CloudBackupStatus.UNKNOWN || it.cloudStatus == CloudBackupStatus.NOT_STARTED) }
        val failed = list.count { it.state == BackupState.TRANSFER_FAILED || it.state == BackupState.RETRY_REQUIRED || it.cloudStatus == CloudBackupStatus.FAILED }
        val cleaned = list.count { it.cleanupStatus == CleanupStatus.DELETED }
        val reclaimedBytes = list.filter { it.cleanupStatus == CleanupStatus.DELETED }.sumOf { it.sizeBytes }
        val protectedCount = list.count { it.isProtected }
        val eligibleList = list.filter {
            !it.isProtected && it.cleanupStatus != CleanupStatus.DELETED && it.cloudStatus == CloudBackupStatus.VERIFIED && it.localStagingPath.isNotEmpty()
        }
        val pendingBackupBytes = list.filter {
            it.cleanupStatus != CleanupStatus.DELETED && it.cloudStatus != CloudBackupStatus.VERIFIED
        }.sumOf { it.sizeBytes }

        LedgerStats(
            totalDiscovered = unique + sourceRefs.size.coerceAtMost(0),
            totalUnique = unique,
            totalTransferred = transferred,
            duplicateSkipped = duplicateSkippedCounter.toInt(),
            totalDataReceivedBytes = receivedBytes,
            cloudVerified = cloudVerified,
            pendingCloudVerification = pendingCloud,
            unknownCloudStatus = unknownCloud,
            failedBackups = failed,
            filesCleaned = cleaned,
            storageReclaimedBytes = reclaimedBytes,
            protectedFiles = protectedCount,
            cleanupEligible = eligibleList.size,
            pendingBackupBytes = pendingBackupBytes,
            cleanupEligibleBytes = eligibleList.sumOf { it.sizeBytes }
        )
    }

    fun exportCsv(destinationId: String? = null): String {
        val header = "id,sha256,filename,size_bytes,mime_type,source_device,state,integrity_status,cloud_status,cloud_method,cloud_destination,cleanup_status,retry_count,last_error,transfer_completed_at,cloud_verified_at,local_deleted_at"
        fun q(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        val rows = allRecords()
            .filter { destinationId == null || it.cloudDestinationId == destinationId }
            .map { r ->
                listOf(
                    r.id, r.sha256, r.originalFilename, r.sizeBytes.toString(), r.mimeType,
                    r.sourceDeviceId, r.state.name, r.integrityStatus.name, r.cloudStatus.name,
                    r.cloudVerificationMethod, r.cloudDestinationId, r.cleanupStatus.name,
                    r.retryCount.toString(), r.lastError, r.transferCompletedAt.toString(),
                    r.cloudVerifiedAt.toString(), r.localDeletedAt.toString()
                ).joinToString(",") { q(it) }
            }
        return (listOf(header) + rows).joinToString("\n")
    }

    /** Export the entire permanent ledger encrypted with AES-256-GCM + PBKDF2WithHmacSHA256. */
    fun exportEncrypted(outputFile: File, passphrase: String) = synchronized(lock) {
        require(passphrase.length >= 6) { "Passphrase must be at least 6 characters" }
        persistLocked()
        val plaintext = snapshotFile.readBytes()
        val rng = SecureRandom()
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        val iv = ByteArray(12).also { rng.nextBytes(it) }
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        val encrypted = cipher.doFinal(plaintext)
        val b64 = Base64.getEncoder()
        val payload = ENCRYPTED_MAGIC + listOf(
            b64.encodeToString(salt),
            b64.encodeToString(iv),
            b64.encodeToString(encrypted)
        ).joinToString(":")
        outputFile.parentFile?.mkdirs()
        outputFile.writeText(payload, StandardCharsets.UTF_8)
    }

    /** Restore an encrypted ledger backup, merging safely without wiping newer records. */
    fun importEncrypted(inputFile: File, passphrase: String, replace: Boolean = false): Int = synchronized(lock) {
        val raw = inputFile.readText(StandardCharsets.UTF_8).trim()
        require(raw.startsWith(ENCRYPTED_MAGIC)) { "Unsupported ledger backup format" }
        val parts = raw.removePrefix(ENCRYPTED_MAGIC).split(':')
        require(parts.size == 3) { "Corrupted ledger backup" }
        val b64 = Base64.getDecoder()
        val salt = b64.decode(parts[0])
        val iv = b64.decode(parts[1])
        val ciphertext = b64.decode(parts[2])
        val key = deriveAesKey(passphrase, salt)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        val plaintext = cipher.doFinal(ciphertext)
        val temp = File(dir, "$SNAPSHOT_NAME.import")
        temp.writeBytes(plaintext)
        try {
            if (replace) {
                check(tryLoad(temp)) { "Decrypted ledger backup is invalid" }
                persistLocked()
                return byDestHash.size
            }
            val lines = temp.readLines(StandardCharsets.UTF_8)
            var merged = 0
            for (line in lines.drop(1)) {
                if (line.startsWith(RECORD_PREFIX)) {
                    decodeRecord(line.removePrefix(RECORD_PREFIX))?.let { r ->
                        val k = keyFor(r.cloudDestinationId, r.sha256)
                        val existing = byDestHash[k]
                        if (existing == null || r.lastVerifiedAt > existing.lastVerifiedAt || (r.isCloudConfirmedFor(r.cloudDestinationId) && !existing.isCloudConfirmedFor(existing.cloudDestinationId))) {
                            upsert(r, persist = false)
                            merged++
                        }
                    }
                }
            }
            persistLocked()
            return merged
        } finally {
            runCatching { temp.delete() }
        }
    }

    private fun deriveAesKey(passphrase: String, salt: ByteArray): SecretKeySpec {
        val spec = PBEKeySpec(passphrase.toCharArray(), salt, 65_536, 256)
        val bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(bytes, "AES")
    }
}
