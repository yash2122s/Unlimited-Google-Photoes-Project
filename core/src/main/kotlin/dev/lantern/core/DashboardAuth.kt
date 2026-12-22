package dev.lantern.core

import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

enum class DashboardRole { ADMIN, VIEWER }

data class DashboardSession(
    val id: String,
    val role: DashboardRole,
    val deviceLabel: String,
    val ip: String,
    val createdAt: Long,
    val lastSeenAt: Long
)

/**
 * Permanent trusted-device authentication for the Lantern local web dashboard.
 *
 * - Passwords are stored as salted PBKDF2WithHmacSHA256 hashes (never plaintext).
 * - Session tokens are stored hashed (SHA-256) in a persistent Book file.
 * - Sessions have NO automatic timeout: they survive browser refreshes, browser restarts,
 *   device reboots, Hub restarts, and 30+ days of inactivity.
 * - Sessions are invalidated ONLY on manual logout, individual device removal,
 *   logout-all, cookie clearing, or password change.
 */
class DashboardAuthManager(
    dir: File,
    private val legacyTokenProvider: () -> String = { "" }
) {
    private val store = Book(File(dir, "dashboard-auth.properties"))
    private val rng = SecureRandom()
    private val lock = Any()

    companion object {
        const val DEFAULT_ADMIN_PASSWORD = "12345"
    }

    init {
        synchronized(lock) {
            if (store["adminHash"].isEmpty()) {
                val initial = DEFAULT_ADMIN_PASSWORD
                setPasswordLocked("adminHash", initial)
                store.put("initialAdminPassword" to initial)
            }
        }
    }

    /** Returns the auto-generated initial password only before the user changes it. */
    val initialPasswordHint: String
        get() = store["initialAdminPassword"]

    val hasViewerAccount: Boolean
        get() = store["viewerHash"].isNotEmpty()

    private fun hashPassword(password: String, salt: ByteArray): String {
        val spec = PBEKeySpec(password.toCharArray(), salt, 50_000, 256)
        val derived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return Base64.getEncoder().encodeToString(salt) + ":" + Base64.getEncoder().encodeToString(derived)
    }

    private fun verifyPasswordHash(password: String, stored: String): Boolean {
        if (stored.isEmpty() || ':' !in stored) return false
        val salt = runCatching { Base64.getDecoder().decode(stored.substringBefore(':')) }.getOrNull() ?: return false
        val expected = stored.substringAfter(':')
        val actual = hashPassword(password, salt).substringAfter(':')
        return MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), actual.toByteArray(Charsets.UTF_8))
    }

    private fun setPasswordLocked(key: String, password: String) {
        val salt = ByteArray(16).also { rng.nextBytes(it) }
        store.put(key to hashPassword(password, salt))
    }

    /**
     * Authenticate with either the Admin or Viewer password.
     * Returns (rawSessionToken, session) or null if invalid.
     */
    fun login(password: String, deviceLabel: String, ip: String): Pair<String, DashboardSession>? = synchronized(lock) {
        val trimmed = password
        if (trimmed.isEmpty()) return null
        val role = when {
            verifyPasswordHash(trimmed, store["adminHash"]) -> DashboardRole.ADMIN
            verifyPasswordHash(trimmed, store["viewerHash"]) -> DashboardRole.VIEWER
            else -> return null
        }
        val rawToken = ByteArray(32).also { rng.nextBytes(it) }.hex()
        val tokenHash = hash(rawToken)
        val now = System.currentTimeMillis()
        val cleanLabel = deviceLabel.replace("|", " ").trim().take(64).ifEmpty { "Browser" }
        val cleanIp = ip.replace("|", " ").trim().take(48)
        store.put("sess.$tokenHash" to "${role.name}|$cleanLabel|$cleanIp|$now|$now")
        val session = DashboardSession(
            id = tokenHash.take(12),
            role = role,
            deviceLabel = cleanLabel,
            ip = cleanIp,
            createdAt = now,
            lastSeenAt = now
        )
        rawToken to session
    }

    /**
     * Verify a raw session token (permanent — no expiration!).
     * Also accepts the legacy v2.0 webDashboardToken as ADMIN for backward compatibility.
     */
    fun verifyToken(rawToken: String): DashboardSession? {
        if (rawToken.isEmpty()) return null
        val legacy = legacyTokenProvider()
        if (legacy.isNotEmpty() && MessageDigest.isEqual(legacy.toByteArray(Charsets.UTF_8), rawToken.toByteArray(Charsets.UTF_8))) {
            val now = System.currentTimeMillis()
            return DashboardSession("legacy", DashboardRole.ADMIN, "Legacy Token", "", now, now)
        }
        val tokenHash = hash(rawToken)
        val key = "sess.$tokenHash"
        val raw = store[key]
        if (raw.isEmpty()) return null
        val parts = raw.split('|')
        if (parts.size < 5) return null
        val role = runCatching { DashboardRole.valueOf(parts[0]) }.getOrNull() ?: return null
        val createdAt = parts[3].toLongOrNull() ?: 0L
        val lastSeenAt = parts[4].toLongOrNull() ?: createdAt
        val now = System.currentTimeMillis()
        // Lazily update lastSeenAt (at most once per 10 minutes to minimize flash writes)
        if (now - lastSeenAt > 600_000L) {
            store.put(key to "${role.name}|${parts[1]}|${parts[2]}|$createdAt|$now")
        }
        return DashboardSession(
            id = tokenHash.take(12),
            role = role,
            deviceLabel = parts[1],
            ip = parts[2],
            createdAt = createdAt,
            lastSeenAt = maxOf(lastSeenAt, now)
        )
    }

    /** Change admin password and immediately revoke ALL existing trusted-device sessions. */
    fun changeAdminPassword(newPassword: String) = synchronized(lock) {
        require(newPassword.length >= 4) { "Password must be at least 4 characters" }
        setPasswordLocked("adminHash", newPassword)
        store.put("initialAdminPassword" to "")
        revokeAllLocked()
    }

    /** Set or clear (empty string) the read-only Viewer password. */
    fun setViewerPassword(newPassword: String) = synchronized(lock) {
        if (newPassword.isEmpty()) {
            store.put("viewerHash" to "")
            val toRemove = store.entries("sess.").filter { it.value.startsWith("VIEWER|") }.keys.map { it to "" }
            if (toRemove.isNotEmpty()) store.put(*toRemove.toTypedArray())
        } else {
            require(newPassword.length >= 4) { "Viewer password must be at least 4 characters" }
            setPasswordLocked("viewerHash", newPassword)
            val toRemove = store.entries("sess.").filter { it.value.startsWith("VIEWER|") }.keys.map { it to "" }
            if (toRemove.isNotEmpty()) store.put(*toRemove.toTypedArray())
        }
    }

    fun listSessions(): List<DashboardSession> = synchronized(lock) {
        store.entries("sess.").mapNotNull { (k, v) ->
            val tokenHash = k.removePrefix("sess.")
            val p = v.split('|')
            if (p.size < 5) return@mapNotNull null
            val role = runCatching { DashboardRole.valueOf(p[0]) }.getOrNull() ?: return@mapNotNull null
            DashboardSession(
                id = tokenHash.take(12),
                role = role,
                deviceLabel = p[1],
                ip = p[2],
                createdAt = p[3].toLongOrNull() ?: 0L,
                lastSeenAt = p[4].toLongOrNull() ?: 0L
            )
        }.sortedByDescending { it.lastSeenAt }
    }

    fun revokeByToken(rawToken: String) = synchronized(lock) {
        if (rawToken.isEmpty()) return
        store.put("sess.${hash(rawToken)}" to "")
    }

    fun revokeById(idPrefix: String): Boolean = synchronized(lock) {
        if (idPrefix.length < 6) return false
        val match = store.entries("sess.").keys.firstOrNull { it.removePrefix("sess.").startsWith(idPrefix) } ?: return false
        store.put(match to "")
        true
    }

    fun revokeAllSessions() = synchronized(lock) { revokeAllLocked() }

    private fun revokeAllLocked() {
        val clears = store.entries("sess.").keys.map { it to "" }
        if (clears.isNotEmpty()) store.put(*clears.toTypedArray())
    }
}
