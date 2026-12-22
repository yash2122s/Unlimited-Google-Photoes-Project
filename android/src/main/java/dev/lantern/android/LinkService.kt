package dev.lantern.android

import android.app.*
import android.content.*
import android.net.*
import android.net.wifi.WifiManager
import android.os.*
import dev.lantern.core.*

object Session {
    @Volatile private var instance: Engine? = null
    fun engine(context: Context): Engine = instance ?: synchronized(this) {
        instance ?: context.applicationContext.let { app ->
            Engine(
                dir = app.filesDir,
                device = Build.MODEL,
                tree = { SafTree(app, app.contentResolver, it) },
                online = {
                    val mgr = app.getSystemService(ConnectivityManager::class.java)
                    @Suppress("DEPRECATION")
                    val lan = mgr.allNetworks.firstOrNull { n ->
                        mgr.getNetworkCapabilities(n)?.let {
                            it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                        } == true
                    }
                    // Bind Lantern to the Wi-Fi network even when it has NO internet access,
                    // preventing traffic from ever routing over mobile data.
                    val hotspot = dev.lantern.core.addresses {
                        it.name.startsWith("ap") || it.name.startsWith("swlan") || it.name.startsWith("softap")
                    }.isNotEmpty()
                    val bindTarget = if (hotspot) null else lan
                    if (mgr.boundNetworkForProcess != bindTarget) mgr.bindProcessToNetwork(bindTarget)
                    lan != null || hotspot || dev.lantern.core.addresses {
                        it.name.startsWith("wlan")
                    }.isNotEmpty()
                },
                stagingDirResolver = { AndroidPlatform.resolveTreeDiskDir(it) },
                ssidProvider = { AndroidPlatform.currentWifiSsid(app) },
                telemetryProvider = { AndroidPlatform.readTelemetry(app) },
                spaceProvider = { AndroidPlatform.storageSpace(it) },
                nodePathResolver = { _, node -> AndroidPlatform.resolveDocIdDiskPath(node.id)?.absolutePath ?: node.id }
            ).also { instance = it }
        }
    }
}

class LinkService : Service() {
    private lateinit var engine: Engine
    private val handler = Handler(Looper.getMainLooper())
    private var multicast: WifiManager.MulticastLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wake: PowerManager.WakeLock? = null
    private var networkMonitor: AndroidNetworkMonitor? = null
    private var mediaObserver: MediaChangeObserver? = null
    private var last = ""
    private var lastLowStorageAlertAt = 0L

    private fun note(): Notification {
        val launchIntent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val launch = PendingIntent.getActivity(this, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE)
        val p = engine.transfer
        val req = if (engine.receiving) engine.pairRequests.firstOrNull() else null
        val text = when {
            req != null -> "Connection request from ${req.device} · Code ${req.code}"
            p.active && p.fileTotal > 0L -> "${p.file} · ${percent(p.fileBytes, p.fileTotal)}% · ${formatSpeed(p.bytesPerSec)} (${formatMbps(p.bytesPerSec)})"
            else -> engine.message
        }
        return Notification.Builder(this, "link")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(if (engine.receiving) "Lantern v2.0 · Receiving Hub" else "Lantern v2.0 · Sender")
            .setContentText(text)
            .setContentIntent(launch)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    private fun maybeAlertLowStorage() {
        if (!engine.receiving) return
        val now = System.currentTimeMillis()
        if (now - lastLowStorageAlertAt < 30 * 60_000L) return
        val snap = engine.storageSnapshot()
        if (snap.pressure != StoragePressure.NORMAL) {
            lastLowStorageAlertAt = now
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val n = Notification.Builder(this, AndroidPlatform.ALERT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Lantern Hub storage ${snap.pressure.name.lowercase()}")
                .setContentText("${formatBytes(snap.availableBytes)} free (reserve ${formatBytes(snap.reservedBytes)}). Transfers pause automatically if full.")
                .setAutoCancel(true)
                .build()
            nm.notify(73, n)
        }
    }

    private val refresh = object : Runnable {
        override fun run() {
            val p = engine.transfer
            val req = if (engine.receiving) engine.pairRequests.firstOrNull() else null
            val sig = when {
                req != null -> "REQ|${req.id}|${engine.requestTick}"
                p.active -> "${p.file}|${percent(p.fileBytes, p.fileTotal)}|${formatSpeed(p.bytesPerSec)}"
                else -> engine.message
            }
            if (sig != last) {
                last = sig
                getSystemService(NotificationManager::class.java)?.notify(72, note())
            }
            maybeAlertLowStorage()
            handler.postDelayed(this, 1500)
        }
    }

    override fun onCreate() {
        super.onCreate()
        engine = Session.engine(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("link", "Local transfers", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(AndroidPlatform.ALERT_CHANNEL_ID, "Backup alerts", NotificationManager.IMPORTANCE_DEFAULT))
        networkMonitor = AndroidNetworkMonitor(this) { engine.triggerNetworkChanged() }
        mediaObserver = MediaChangeObserver(this, handler) {
            if (!engine.receiving) {
                engine.logs.info("MEDIA", "Detected new media via MediaStore — waking sender")
                engine.triggerNetworkChanged()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(72, note())
        if (!engine.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (multicast == null) {
            multicast = applicationContext.getSystemService(WifiManager::class.java)
                .createMulticastLock("Lantern:discovery").apply { acquire() }
        }
        if (wifiLock == null) {
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = applicationContext.getSystemService(WifiManager::class.java).createWifiLock(mode, "Lantern:wifi").apply { acquire() }
        }
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Lantern:local-transfer").apply { acquire() }
        }
        networkMonitor?.start()
        if (!engine.receiving) mediaObserver?.start() else mediaObserver?.stop()
        AndroidPlatform.scheduleCleanupJob(this, engine)
        engine.start()
        handler.removeCallbacks(refresh)
        handler.post(refresh)
        return START_STICKY
    }

    override fun onBind(intent: Intent?) = null

    override fun onDestroy() {
        handler.removeCallbacks(refresh)
        networkMonitor?.stop()
        mediaObserver?.stop()
        engine.stop()
        multicast?.let { if (it.isHeld) it.release() }
        wifiLock?.let { if (it.isHeld) it.release() }
        wake?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }
}

class WakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action == Intent.ACTION_BOOT_COMPLETED ||
            action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
            action == Intent.ACTION_MY_PACKAGE_REPLACED
        ) {
            val engine = Session.engine(context)
            engine.logs.info("BOOT", "Received $action — restoring Lantern automation")
            if (engine.enabled) {
                runCatching {
                    context.startForegroundService(Intent(context, LinkService::class.java))
                }
            }
            AndroidPlatform.scheduleCleanupJob(context, engine)
        }
    }
}
