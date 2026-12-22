package dev.lantern.android

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.*
import android.database.ContentObserver
import android.net.*
import android.net.wifi.WifiManager
import android.os.*
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import dev.lantern.core.*
import java.io.File

object AndroidPlatform {
    const val CLEANUP_JOB_ID = 4201
    const val ALERT_CHANNEL_ID = "lantern_alerts"

    fun resolveDocIdDiskPath(docId: String): File? {
        val colon = docId.indexOf(':')
        if (colon <= 0) return null
        val volume = docId.substring(0, colon)
        val rel = docId.substring(colon + 1).trimStart('/')
        return if (volume.equals("primary", true)) {
            @Suppress("DEPRECATION")
            File(Environment.getExternalStorageDirectory(), rel)
        } else {
            File("/storage/$volume", rel)
        }
    }

    fun resolveTreeDiskDir(treeUriString: String): File? {
        if (treeUriString.isEmpty()) return null
        return runCatching {
            val uri = Uri.parse(treeUriString)
            val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
            resolveDocIdDiskPath(docId)?.takeIf { it.isDirectory }
        }.getOrNull()
    }

    fun storageSpace(dir: File): Pair<Long, Long> = runCatching {
        val stat = StatFs(dir.absolutePath)
        stat.totalBytes to stat.availableBytes
    }.getOrDefault(0L to 0L)

    fun readTelemetry(context: Context): DeviceTelemetry = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) (level * 100) / scale else -1
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val tempC = tempTenths / 10.0
        val am = context.getSystemService(android.app.ActivityManager::class.java)
        val memInfo = android.app.ActivityManager.MemoryInfo()
        val (ramUsed, ramTotal) = if (am != null) {
            am.getMemoryInfo(memInfo)
            (memInfo.totalMem - memInfo.availMem).coerceAtLeast(0L) to memInfo.totalMem
        } else -1L to -1L
        val thermal = when {
            tempC >= 45.0 -> "CRITICAL"
            tempC >= 40.0 -> "WARM"
            else -> "NORMAL"
        }
        DeviceTelemetry(
            batteryPercent = pct,
            charging = charging,
            temperatureC = tempC,
            cpuPercent = -1.0,
            ramUsedBytes = ramUsed,
            ramTotalBytes = ramTotal,
            batteryVoltageMv = voltageMv,
            thermalStatus = thermal
        )
    }.getOrDefault(DeviceTelemetry())

    @Suppress("DEPRECATION")
    fun currentWifiSsid(context: Context): String? = runCatching {
        val wm = context.applicationContext.getSystemService(WifiManager::class.java) ?: return null
        wm.connectionInfo?.ssid?.trim('"')?.takeIf { it.isNotEmpty() && it != "<unknown ssid>" }
    }.getOrNull()

    fun isIgnoringBatteryOptimizations(context: Context): Boolean = runCatching {
        val pm = context.getSystemService(PowerManager::class.java) ?: return false
        pm.isIgnoringBatteryOptimizations(context.packageName)
    }.getOrDefault(false)

    fun openBatteryOptimizationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }.onFailure {
            runCatching {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }

    fun openAppNotificationSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    fun scheduleCleanupJob(context: Context, engine: Engine) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val sched = engine.cleanupEngine.schedule()
        if (!engine.receiving || sched == CleanupSchedule.DISABLED || sched == CleanupSchedule.MANUAL) {
            scheduler.cancel(CLEANUP_JOB_ID)
            return
        }
        val intervalMs = if (sched == CleanupSchedule.CUSTOM) {
            (engine.settings["cleanupCustomHours"].toLongOrNull() ?: 5L).coerceIn(1L, 168L) * 3_600_000L
        } else sched.intervalMs.coerceAtLeast(15L * 60_000L)

        val job = JobInfo.Builder(CLEANUP_JOB_ID, ComponentName(context, AutomationJobService::class.java))
            .setPeriodic(intervalMs)
            .setPersisted(true)
            .setRequiresDeviceIdle(false)
            .build()
        runCatching { scheduler.schedule(job) }
    }
}

/**
 * Event-driven Wi-Fi / LAN monitor.
 * Explicitly does NOT require NET_CAPABILITY_INTERNET or NET_CAPABILITY_VALIDATED
 * so local transfers work even when the home router has no internet access.
 */
class AndroidNetworkMonitor(
    private val context: Context,
    private val onLanChanged: () -> Unit
) {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var registered = false
    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = onLanChanged()
        override fun onLost(network: Network) = onLanChanged()
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = onLanChanged()
    }

    fun start() {
        if (registered || cm == null) return
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        runCatching {
            cm.registerNetworkCallback(request, callback)
            registered = true
        }
    }

    fun stop() {
        if (!registered || cm == null) return
        runCatching { cm.unregisterNetworkCallback(callback) }
        registered = false
    }
}

/**
 * Debounced MediaStore ContentObserver to detect newly captured photos and videos immediately.
 */
class MediaChangeObserver(
    private val context: Context,
    private val handler: Handler,
    private val onMediaChanged: () -> Unit
) {
    private var registered = false
    private val debounce = Runnable { onMediaChanged() }
    private val observer = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            handler.removeCallbacks(debounce)
            handler.postDelayed(debounce, 2500L)
        }
    }

    fun start() {
        if (registered) return
        val cr = context.contentResolver
        runCatching {
            cr.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, observer)
            cr.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
            registered = true
        }
    }

    fun stop() {
        if (!registered) return
        handler.removeCallbacks(debounce)
        runCatching { context.contentResolver.unregisterContentObserver(observer) }
        registered = false
    }
}

/**
 * Platform JobScheduler service for periodic storage cleanup checks (default every 5 hours)
 * and ledger reconciliation. Survives device reboots via setPersisted(true).
 */
class AutomationJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val engine = Session.engine(this)
        if (!engine.receiving) return false
        Thread({
            try {
                engine.cloudManager.verifyPending()
                val staging = AndroidPlatform.resolveTreeDiskDir(engine.folder)
                if (staging != null) {
                    val report = engine.cleanupEngine.runCleanup(staging)
                    engine.logs.info("JOB", "Scheduled cleanup finished: deleted=${report.deleted}, skipped=${report.skipped}")
                }
            } catch (e: Exception) {
                engine.logs.warn("JOB", "Scheduled cleanup error: ${e.message}")
            } finally {
                jobFinished(params, false)
            }
        }, "lantern-cleanup-job").start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
