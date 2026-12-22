package dev.lantern.core

/**
 * Capability reported by a cloud backup verification provider.
 * Honest capability reporting guarantees Lantern never claims cloud backup
 * success or performs unsafe deletion without verifiable per-file evidence.
 */
enum class CloudCapability {
    /** No verification mechanism available; automatic cleanup is permanently blocked. */
    UNAVAILABLE,
    /** Automatic per-file verification unavailable; user-assisted confirmation or native app cleanup is required. */
    USER_ASSISTED,
    /** Supported API or receipt provider can cryptographically/reliably verify individual files. */
    PER_FILE_SUPPORTED
}

enum class CloudVerificationOutcome {
    VERIFIED,
    PENDING,
    UNKNOWN,
    FAILED
}

data class CloudProof(
    val method: String,
    val timestamp: Long,
    val destinationId: String,
    val sha256: String,
    val referenceId: String = "",
    val evidence: String = ""
)

data class CloudVerificationResult(
    val outcome: CloudVerificationOutcome,
    val proof: CloudProof? = null,
    val message: String = ""
)

interface CloudVerifier {
    val id: String
    val displayName: String
    val capability: CloudCapability
    val automaticPerFileSupported: Boolean
    val limitationMessage: String
    fun verify(record: BackupRecord): CloudVerificationResult
}

/**
 * Default verifier for media placed in DCIM/Lantern/ and uploaded by the Google Photos Android app.
 *
 * Official API limitation:
 * - As of March 2025, Google restricted Google Photos Library API scopes (photoslibrary.readonly
 *   was removed). Third-party apps cannot query whether arbitrary files uploaded by the Google Photos
 *   Android app have completed cloud backup.
 * - Android MediaStore does not expose per-file Google Photos cloud backup status.
 *
 * Therefore, this verifier NEVER fabricates verification from elapsed time, internet availability,
 * notifications, MediaStore indexing, or missing local files. Files remain protected unless
 * explicitly confirmed via a supported mechanism or removed safely by Google Photos "Free up space".
 */
class GooglePhotosAppVerifier : CloudVerifier {
    override val id: String = "google-photos-app"
    override val displayName: String = "Google Photos (Android App)"
    override val capability: CloudCapability = CloudCapability.USER_ASSISTED
    override val automaticPerFileSupported: Boolean = false
    override val limitationMessage: String =
        "Google Photos does not expose an official API to confirm per-file backup status for media uploaded by the Google Photos app. " +
            "Automatic deletion stays blocked for safety. Use Google Photos → \"Free up space\" on the Hub or confirm verified batches manually."

    override fun verify(record: BackupRecord): CloudVerificationResult {
        if (record.isCloudConfirmedFor(record.cloudDestinationId)) {
            return CloudVerificationResult(
                CloudVerificationOutcome.VERIFIED,
                CloudProof(
                    method = record.cloudVerificationMethod,
                    timestamp = record.cloudVerifiedAt,
                    destinationId = record.cloudDestinationId,
                    sha256 = record.sha256,
                    evidence = "Previously recorded verification"
                ),
                "Confirmed"
            )
        }
        return CloudVerificationResult(
            CloudVerificationOutcome.UNKNOWN,
            null,
            limitationMessage
        )
    }
}

/**
 * Manages active cloud verification provider and isolates verification records per cloud destination.
 * Switching cloud backup destination NEVER reuses verification records from the previous destination.
 */
class CloudVerificationManager(
    private val settings: Book,
    private val ledger: LedgerStore,
    @Volatile var activeVerifier: CloudVerifier = GooglePhotosAppVerifier()
) {
    val destinationId: String
        get() = settings["cloudDestinationId"].ifEmpty { "google-photos-default" }

    val capability: CloudCapability
        get() = activeVerifier.capability

    val automaticCleanupPermitted: Boolean
        get() = activeVerifier.automaticPerFileSupported

    val limitationMessage: String
        get() = activeVerifier.limitationMessage

    fun switchDestination(newDestinationId: String) {
        val cleanId = newDestinationId.trim().ifEmpty { "google-photos-default" }
        val prev = destinationId
        if (prev != cleanId) {
            settings.put("cloudDestinationId" to cleanId, "lastDestination" to "")
        }
    }

    /**
     * Evaluate a single ledger record against the active verifier.
     * Never uses elapsed time, internet presence, or missing local files as proof.
     */
    fun checkRecord(record: BackupRecord): CloudVerificationResult {
        if (record.cloudDestinationId != destinationId) {
            return CloudVerificationResult(
                CloudVerificationOutcome.UNKNOWN,
                null,
                "Record belongs to a different cloud destination (${record.cloudDestinationId})"
            )
        }
        val result = activeVerifier.verify(record)
        if (result.outcome == CloudVerificationOutcome.VERIFIED && result.proof != null) {
            ledger.markCloudVerified(
                destinationId = destinationId,
                sha256 = record.sha256,
                method = result.proof.method,
                verifiedAt = result.proof.timestamp
            )
        }
        return result
    }

    /**
     * Explicit user-assisted confirmation for a specific verified file/hash after the user
     * confirms in Google Photos that the exact item is backed up.
     */
    fun confirmUserAssisted(sha256: String, note: String = "User confirmed in Google Photos"): BackupRecord? {
        val rec = ledger.get(destinationId, sha256) ?: return null
        if (rec.integrityStatus != IntegrityStatus.VERIFIED) return null
        return ledger.markCloudVerified(
            destinationId = destinationId,
            sha256 = sha256,
            method = "user-assisted:$note".take(80),
            verifiedAt = System.currentTimeMillis()
        )
    }

    /**
     * Scan records that need cloud verification and update ledger safely.
     */
    fun verifyPending(): Int {
        if (!activeVerifier.automaticPerFileSupported) return 0
        var confirmed = 0
        for (rec in ledger.allRecords()) {
            if (rec.cloudDestinationId != destinationId) continue
            if (rec.integrityStatus != IntegrityStatus.VERIFIED) continue
            if (rec.isCloudConfirmedFor(destinationId)) continue
            val res = checkRecord(rec)
            if (res.outcome == CloudVerificationOutcome.VERIFIED) confirmed++
        }
        return confirmed
    }
}
