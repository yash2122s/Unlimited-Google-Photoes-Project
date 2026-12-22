package dev.lantern.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ThreadLocalRandom

/**
 * Trusted home network configuration.
 * SSID is NEVER used alone for security; hub identity is always verified via
 * ECDSA certificate pinning and authenticated pairing tokens.
 */
data class TrustedNetworkPolicy(
    val trustedSsids: Set<String> = emptySet(),
    val requireTrustedSsid: Boolean = false,
    val autoSyncEnabled: Boolean = true,
    val wifiOnly: Boolean = true
) {
    fun isNetworkAllowed(currentSsid: String?, isWifiOrLan: Boolean): Boolean {
        if (wifiOnly && !isWifiOrLan) return false
        if (!requireTrustedSsid || trustedSsids.isEmpty()) return true
        val cleanSsid = currentSsid?.trim('"')?.trim().orEmpty()
        if (cleanSsid.isEmpty() || cleanSsid == "<unknown ssid>") return false
        return trustedSsids.any { it.equals(cleanSsid, ignoreCase = true) }
    }
}

/**
 * Configurable folder rule with include/exclude filtering and media type selection.
 */
data class FolderRule(
    val key: String,
    val displayName: String,
    val enabled: Boolean = true,
    val includeImages: Boolean = true,
    val includeVideos: Boolean = true,
    val excludePatterns: List<String> = listOf(".thumbnails", ".trashed", ".pending")
) {
    fun matches(path: String, node: Node): Boolean {
        if (!enabled) return false
        val lower = path.lowercase()
        if (excludePatterns.any { it.isNotBlank() && lower.contains(it.lowercase()) }) return false
        val isImg = node.mime.startsWith("image/") || isImageExt(node.name)
        val isVid = node.mime.startsWith("video/") || isVideoExt(node.name)
        if (!includeImages && isImg) return false
        if (!includeVideos && isVid) return false
        return isImg || isVid
    }

    private fun isImageExt(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in IMAGE_EXTS

    private fun isVideoExt(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in VIDEO_EXTS

    companion object {
        private val IMAGE_EXTS = setOf("jpg","jpeg","png","gif","webp","heic","heif","avif","bmp","tif","tiff","dng","raw","cr2","cr3","nef","arw","raf","orf","rw2","svg","jxl")
        private val VIDEO_EXTS = setOf("mp4","mov","m4v","mkv","avi","webm","3gp","3g2","mts","m2ts","ts","mpg","mpeg","wmv","flv","ogv","vob")
    }
}

/**
 * Exponential backoff with jitter to avoid aggressive infinite retry loops.
 */
class BackoffPolicy(
    private val initialMs: Long = 3_000L,
    private val maxMs: Long = 60_000L,
    private val multiplier: Double = 2.0,
    private val jitterRatio: Double = 0.2
) {
    private var attempt = 0

    fun nextDelayMs(): Long {
        val base = (initialMs * Math.pow(multiplier, attempt.toDouble())).toLong().coerceIn(initialMs, maxMs)
        attempt = (attempt + 1).coerceAtMost(12)
        val jitter = (base * jitterRatio * (ThreadLocalRandom.current().nextDouble() * 2.0 - 1.0)).toLong()
        return (base + jitter).coerceIn(1_000L, maxMs)
    }

    fun reset() {
        attempt = 0
    }
}

data class LogEntry(
    val timestamp: Long,
    val level: String,
    val tag: String,
    val message: String
)

/**
 * Thread-safe diagnostic ring buffer with secret redaction and live subscriber hooks.
 * Safe for Copy-All diagnostics export and embedded Web Dashboard live logs.
 */
class DiagnosticLog(private val maxEntries: Int = 500) {
    private val entries = ArrayDeque<LogEntry>(maxEntries)
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(LogEntry) -> Unit>()
    private val timeFmt = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US) }

    fun addListener(listener: (LogEntry) -> Unit) { listeners.add(listener) }
    fun removeListener(listener: (LogEntry) -> Unit) { listeners.remove(listener) }

    fun info(tag: String, message: String) = append("INFO", tag, message)
    fun warn(tag: String, message: String) = append("WARN", tag, message)
    fun error(tag: String, message: String) = append("ERROR", tag, message)

    private fun redact(msg: String): String = msg
        .replace(Regex("""(token["']?\s*[:=]\s*["']?)[0-9a-fA-F]{16,}"""), "$1[REDACTED]")
        .replace(Regex("""(passphrase["']?\s*[:=]\s*["']?)[^\s,;]+"""), "$1[REDACTED]")
        .replace(Regex("""(dashboardToken["']?\s*[:=]\s*["']?)[^\s,;]+"""), "$1[REDACTED]")
        .replace(Regex("""Lantern/1\|[0-9a-f]{64}\|[0-9a-f]{64}"""), "Lantern/1|[REDACTED]|[REDACTED]")

    private fun append(level: String, tag: String, message: String) {
        val entry = LogEntry(System.currentTimeMillis(), level, tag, redact(message))
        synchronized(lock) {
            if (entries.size >= maxEntries) entries.removeFirst()
            entries.addLast(entry)
        }
        for (l in listeners) runCatching { l(entry) }
    }

    fun snapshot(limit: Int = 200): List<LogEntry> = synchronized(lock) {
        entries.toList().takeLast(limit).reversed()
    }

    fun clear() = synchronized(lock) { entries.clear() }

    fun exportText(): String = snapshot(maxEntries).reversed().joinToString("\n") { e ->
        "${timeFmt.get()!!.format(Date(e.timestamp))} [${e.level}] ${e.tag}: ${e.message}"
    }
}

fun formatMbps(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "—"
    val mbps = (bytesPerSec * 8.0) / 1_000_000.0
    return String.format(Locale.US, "%.1f Mbps", mbps)
}

fun formatUptime(startMs: Long, nowMs: Long = System.currentTimeMillis()): String {
    val sec = ((nowMs - startMs) / 1000L).coerceAtLeast(0L)
    val days = sec / 86400
    val hrs = (sec % 86400) / 3600
    val mins = (sec % 3600) / 60
    return when {
        days > 0 -> "${days}d ${hrs}h ${mins}m"
        hrs > 0 -> "${hrs}h ${mins}m"
        else -> "${mins}m ${sec % 60}s"
    }
}

data class TelemetrySample(
    val timestamp: Long,
    val cpuPercent: Double,
    val ramPercent: Double,
    val batteryPercent: Int,
    val temperatureC: Double,
    val speedBps: Long,
    val storageUsedPercent: Double
)

/**
 * Thread-safe bounded ring buffer for real-time HomeDroid dashboard graphs.
 */
class TelemetryHistory(private val maxSamples: Int = 720) {
    private val samples = ArrayDeque<TelemetrySample>(maxSamples)
    private val lock = Any()

    fun record(sample: TelemetrySample) = synchronized(lock) {
        if (samples.size >= maxSamples) samples.removeFirst()
        samples.addLast(sample)
    }

    fun window(windowMs: Long, maxPoints: Int = 120): List<TelemetrySample> = synchronized(lock) {
        val cutoff = System.currentTimeMillis() - windowMs
        val filtered = samples.filter { it.timestamp >= cutoff }
        if (filtered.size <= maxPoints) return filtered
        val step = (filtered.size.toDouble() / maxPoints).coerceAtLeast(1.0)
        val out = ArrayList<TelemetrySample>(maxPoints)
        var idx = 0.0
        while (idx.toInt() < filtered.size && out.size < maxPoints) {
            out.add(filtered[idx.toInt()])
            idx += step
        }
        out
    }
}
