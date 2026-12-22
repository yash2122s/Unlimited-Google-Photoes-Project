package dev.lantern.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.*
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.zxing.*
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeWriter
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import dev.lantern.core.*
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

fun qrBitmap(value: String): Bitmap {
    val m = QRCodeWriter().encode(value, BarcodeFormat.QR_CODE, 512, 512)
    val pixels = IntArray(512 * 512) { if (m[it % 512, it / 512]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
    return Bitmap.createBitmap(pixels, 512, 512, Bitmap.Config.ARGB_8888)
}

class MainActivity : ComponentActivity() {
    private val engine by lazy { Session.engine(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (engine.enabled) startForegroundService(Intent(this, LinkService::class.java))
        setContent {
            val systemDark = isSystemInDarkTheme()
            var dark by remember { mutableStateOf(engine.settings["themeDark"] == "yes" || (engine.settings["themeDark"].isEmpty() && systemDark)) }
            val scheme = if (dark) {
                darkColorScheme(
                    primary = Color(0xFF4CC9B0),
                    secondaryContainer = Color(0xFF1D3A33),
                    background = Color(0xFF0E1511),
                    surface = Color(0xFF16201A)
                )
            } else {
                lightColorScheme(
                    primary = Color(0xFF086650),
                    secondaryContainer = Color(0xFFD4EDE2),
                    background = Color(0xFFF5F7F2),
                    surface = Color(0xFFFFFFFF)
                )
            }
            MaterialTheme(colorScheme = scheme) {
                Screen(dark = dark, onToggleTheme = {
                    dark = !dark
                    engine.settings.put("themeDark" to if (dark) "yes" else "no")
                })
            }
        }
    }

    private fun copyText(label: String, text: String) {
        getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun readQr(uri: Uri): String {
        val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(contentResolver, uri)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize((maxOf(info.size.width, info.size.height) / 1600).coerceAtLeast(1))
        }
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return MultiFormatReader().decode(
            BinaryBitmap(HybridBinarizer(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))),
            mapOf(DecodeHintType.TRY_HARDER to true)
        ).text
    }

    @Composable
    private fun StatTile(label: String, value: String, modifier: Modifier = Modifier) {
        Surface(
            modifier = modifier,
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 2.dp
        ) {
            Column(Modifier.padding(10.dp)) {
                Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    @Composable
    private fun Screen(dark: Boolean, onToggleTheme: () -> Unit) {
        val scope = rememberCoroutineScope()
        var tick by remember { mutableIntStateOf(0) }
        var qr by remember { mutableStateOf("") }
        var copied by remember { mutableStateOf(false) }
        var linkInput by remember { mutableStateOf("") }
        var error by remember { mutableStateOf("") }
        var infoMsg by remember { mutableStateOf("") }
        var nearby by remember { mutableStateOf<List<NearbyHub>>(emptyList()) }
        var discovering by remember { mutableStateOf(false) }
        var requestingPin by remember { mutableStateOf("") }
        var pairingStatus by remember { mutableStateOf("") }
        var trustedInput by remember { mutableStateOf(engine.settings["trustedSsids"].replace("|", ", ")) }
        var requireTrusted by remember { mutableStateOf(engine.settings["requireTrustedSsid"] == "yes") }

        fun refreshNearby() {
            if (discovering) return
            scope.launch {
                discovering = true
                nearby = try {
                    withContext(Dispatchers.IO) { discoverNearby() }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Exception) {
                    emptyList()
                }
                discovering = false
            }
        }

        fun runJob(action: () -> Unit) {
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { action() }
                    error = ""
                } catch (e: Exception) {
                    error = e.message ?: "Operation failed"
                }
                tick++
            }
        }

        val choose = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) runJob {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (engine.receiving) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
                contentResolver.takePersistableUriPermission(uri, flags)
                engine.choose(uri.toString())
            }
        }
        val scan = rememberLauncherForActivityResult(ScanContract()) { result ->
            result.contents?.let { runJob { engine.pairWith(it) } }
        }
        val image = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            uri?.let { runJob { engine.pairWith(readQr(it)) } }
        }
        val notify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

        LaunchedEffect(Unit) { while (true) { delay(500); tick++ } }
        LaunchedEffect(qr) { if (qr.isNotEmpty()) { delay(120000); qr = "" } }
        LaunchedEffect(engine.receiving, engine.paired) {
            if (!engine.receiving && !engine.paired) {
                while (true) {
                    discovering = true
                    nearby = try {
                        withContext(Dispatchers.IO) { discoverNearby() }
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Exception) {
                        emptyList()
                    }
                    discovering = false
                    delay(5000)
                }
            } else discovering = false
        }

        tick
        engine.requestTick
        val requests = if (engine.receiving) engine.pairRequests else emptyList()
        val progress = engine.transfer
        val history = engine.history
        val lStats = remember(tick) { engine.ledger.stats(engine.cloudManager.destinationId) }
        val storage = remember(tick) { engine.storageSnapshot() }
        val tel = remember(tick) { AndroidPlatform.readTelemetry(this@MainActivity) }
        val lanIp = remember(tick) { localLanIps().firstOrNull().orEmpty() }
        val timeFmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
        val ignoringBattery = remember(tick) { AndroidPlatform.isIgnoringBatteryOptimizations(this@MainActivity) }

        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                Modifier.systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                // Header
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Lantern v$LANTERN_VERSION", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                        Text(
                            if (engine.receiving) "Autonomous Local Hub & Staging NAS" else "Zero-Touch Local Wi-Fi Backup Sender",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = onToggleTheme) { Text(if (dark) "Light" else "Dark") }
                }

                // Mode Switch
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(false to "Send", true to "Receive as Hub").forEach { (hub, label) ->
                        FilterChip(
                            selected = engine.receiving == hub,
                            onClick = {
                                if (engine.receiving != hub) {
                                    engine.mode(hub)
                                    stopService(Intent(this@MainActivity, LinkService::class.java))
                                    qr = ""; error = ""; infoMsg = ""; tick++
                                }
                            },
                            label = { Text(label) }
                        )
                    }
                }

                // Live Status & Action Bar
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(engine.message, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "IP: ${lanIp.ifEmpty { "Waiting for Wi-Fi" }} · Uptime: ${formatUptime(engine.startedAtMs)}" +
                                        if (tel.batteryPercent >= 0) " · ${tel.batteryPercent}%${if (tel.charging) " ⚡" else ""} (${"%.1f".format(tel.temperatureC)}°C)" else "",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(enabled = engine.folder.isNotEmpty(), onClick = {
                                val on = !engine.enabled
                                engine.settings.put("enabled" to if (on) "yes" else "")
                                if (on) {
                                    if (Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    startForegroundService(Intent(this@MainActivity, LinkService::class.java))
                                } else {
                                    engine.enable(false)
                                    stopService(Intent(this@MainActivity, LinkService::class.java))
                                    qr = ""
                                }
                                tick++
                            }) { Text(if (engine.enabled) "Pause" else "Start") }

                            if (!engine.receiving && engine.paired && engine.folder.isNotEmpty()) {
                                OutlinedButton(onClick = {
                                    if (!engine.enabled) {
                                        engine.settings.put("enabled" to "yes")
                                        if (Build.VERSION.SDK_INT >= 33) notify.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        startForegroundService(Intent(this@MainActivity, LinkService::class.java))
                                    } else engine.scanNow()
                                    tick++
                                }) { Text("Sync now") }
                            }
                            if (engine.receiving && engine.enabled) {
                                OutlinedButton(onClick = {
                                    try { qr = engine.identity.invite(); copied = false; error = "" }
                                    catch (e: Exception) { error = e.message.orEmpty() }
                                }) { Text("Pair device") }
                            }
                        }
                    }
                }

                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (infoMsg.isNotEmpty()) Text(infoMsg, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.bodySmall)

                // Live Transfer Card
                if (progress.active) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(progress.file, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val frac = if (progress.fileTotal > 0L) (progress.fileBytes.toFloat() / progress.fileTotal.toFloat()).coerceIn(0f, 1f) else 1f
                            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${percent(progress.fileBytes, progress.fileTotal)}% · ${formatBytes(progress.fileBytes)} / ${formatBytes(progress.fileTotal)}", style = MaterialTheme.typography.bodySmall)
                                Text("${formatSpeed(progress.bytesPerSec)} · ${formatMbps(progress.bytesPerSec)} · ETA ${formatEta(progress.etaSeconds)}", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }

                // Backup Statistics Grid
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile("Unique", lStats.totalUnique.toString(), Modifier.weight(1f))
                    StatTile("Skipped", lStats.duplicateSkipped.toString(), Modifier.weight(1f))
                    StatTile("Cloud OK", lStats.cloudVerified.toString(), Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile("Unknown", lStats.unknownCloudStatus.toString(), Modifier.weight(1f))
                    StatTile("Cleaned", lStats.filesCleaned.toString(), Modifier.weight(1f))
                    StatTile("Received", formatBytes(lStats.totalDataReceivedBytes), Modifier.weight(1f))
                }

                // Folder Card
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(if (engine.receiving) "Hub staging folder (e.g. DCIM/Lantern)" else "Watched source folder", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (engine.folder.isEmpty()) "No folder selected" else runCatching { DocumentsContract.getTreeDocumentId(Uri.parse(engine.folder)) }.getOrDefault(engine.folder),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(onClick = { choose.launch(null) }) { Text("Choose folder") }
                    }
                }

                // HUB-SPECIFIC SECTIONS
                if (engine.receiving) {
                    // Storage Overview
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Storage Overview · ${storage.pressure.name}", style = MaterialTheme.typography.titleSmall)
                            val usedFrac = if (storage.totalBytes > 0L) (storage.usedBytes.toFloat() / storage.totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
                            LinearProgressIndicator(progress = { usedFrac }, modifier = Modifier.fillMaxWidth())
                            Text(
                                "Free ${formatBytes(storage.availableBytes)} / ${formatBytes(storage.totalBytes)} · Reserve ${formatBytes(storage.reservedBytes)}",
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "Pending cloud: ${formatBytes(storage.pendingBackupBytes)} · Cleanup eligible: ${formatBytes(storage.cleanupEligibleBytes)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    // Cloud Verification & Safe Cleanup Card
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Cloud Verification & Safe Cleanup", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "Capability: ${engine.cloudManager.capability.name}",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(engine.cloudManager.limitationMessage, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.horizontalScroll(rememberScrollState())) {
                                listOf(
                                    CleanupSchedule.EVERY_1H, CleanupSchedule.EVERY_3H,
                                    CleanupSchedule.EVERY_5H, CleanupSchedule.EVERY_12H,
                                    CleanupSchedule.MANUAL, CleanupSchedule.DISABLED
                                ).forEach { s ->
                                    FilterChip(
                                        selected = engine.cleanupEngine.schedule() == s,
                                        onClick = {
                                            engine.cleanupEngine.setSchedule(s)
                                            AndroidPlatform.scheduleCleanupJob(this@MainActivity, engine)
                                            tick++
                                        },
                                        label = { Text(s.label) }
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = {
                                    runJob {
                                        val r = engine.runCleanupNow(dryRun = false)
                                        infoMsg = "Cleanup: ${r.deleted} deleted, ${r.skipped} safely retained (${formatBytes(r.bytesReclaimed)} reclaimed)"
                                    }
                                }) { Text("Run safe cleanup") }
                                OutlinedButton(onClick = {
                                    val enable = !engine.webDashboardEnabled
                                    runJob {
                                        engine.setWebDashboard(enable)
                                        infoMsg = if (enable && engine.webDashboard?.isRunning == true) "Web UI listening on LAN port $WEB_DASHBOARD_PORT"
                                            else if (enable) "Web UI failed to start — check logs"
                                            else "Web UI stopped"
                                    }
                                }) { Text(if (engine.webDashboardEnabled) "Stop Web UI" else "Start Web UI") }
                            }
                            if (engine.webDashboardEnabled) {
                                val url = "http://${lanIp.ifEmpty { "127.0.0.1" }}:$WEB_DASHBOARD_PORT"
                                val running = engine.webDashboard?.isRunning == true
                                val initPw = engine.dashboardAuth.initialPasswordHint
                                var customPw by remember { mutableStateOf("") }
                                Text(
                                    "HomeDroid Dashboard: $url" + if (running) " · Listening on LAN" else " · Starting/Stopped",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                if (initPw.isNotEmpty()) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Text("Default password: $initPw", style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f))
                                        TextButton(onClick = {
                                            copyText("Lantern Dashboard Password", initPw)
                                            infoMsg = "Password copied"
                                        }) { Text("Copy pw") }
                                    }
                                }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedTextField(
                                        value = customPw,
                                        onValueChange = { customPw = it },
                                        singleLine = true,
                                        placeholder = { Text("Custom password (min 4 chars)") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(enabled = customPw.length >= 4, onClick = {
                                        val nextPw = customPw
                                        runJob {
                                            engine.dashboardAuth.changeAdminPassword(nextPw)
                                            infoMsg = "Dashboard password updated"
                                        }
                                        customPw = ""
                                    }) { Text("Set") }
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = {
                                        runJob {
                                            engine.dashboardAuth.changeAdminPassword(DashboardAuthManager.DEFAULT_ADMIN_PASSWORD)
                                            infoMsg = "Password reset to ${DashboardAuthManager.DEFAULT_ADMIN_PASSWORD}"
                                        }
                                    }) { Text("Reset to 12345") }
                                    Spacer(Modifier.weight(1f))
                                    TextButton(onClick = {
                                        copyText("Lantern Web URL", url)
                                        infoMsg = "Dashboard URL copied"
                                    }) { Text("Copy URL") }
                                }
                                Text(
                                    "Other phone unreachable? Keep both on same Wi-Fi, disable Router AP/Client Isolation, and pause mobile data if Wi-Fi has no internet.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    // Incoming pairing requests
                    for (req in requests) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Incoming connection request", style = MaterialTheme.typography.titleSmall)
                                Text("${req.device} · Code ${req.code} · ${req.address}", style = MaterialTheme.typography.bodySmall)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Button(onClick = { engine.respondPair(req.id, true); tick++ }) { Text("Accept") }
                                    OutlinedButton(onClick = { engine.respondPair(req.id, false); tick++ }) { Text("Decline") }
                                }
                            }
                        }
                    }

                    // QR Display
                    if (qr.isNotEmpty()) {
                        val shortCode = engine.identity.shortInviteCode()
                        if (shortCode.isNotEmpty()) {
                            Text("Pairing code · $shortCode", style = MaterialTheme.typography.headlineMedium, modifier = Modifier.align(Alignment.CenterHorizontally))
                            if (lanIp.isNotEmpty()) {
                                Text("Wi-Fi IP · $lanIp · or type $shortCode@$lanIp", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterHorizontally))
                            }
                        }
                        Image(remember(qr) { qrBitmap(qr).asImageBitmap() }, "Pairing QR", Modifier.size(230.dp).align(Alignment.CenterHorizontally))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                            OutlinedButton(onClick = { copyText("Lantern pairing link", qr); copied = true }) {
                                Text(if (copied) "Link copied" else "Copy link")
                            }
                            OutlinedButton(onClick = {
                                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, qr)
                                startActivity(Intent.createChooser(send, "Share Lantern pairing link"))
                            }) { Text("Share") }
                        }
                    }

                    // Paired Devices
                    if (engine.peers.isNotEmpty()) {
                        Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("Paired devices (${engine.peers.size})", style = MaterialTheme.typography.titleSmall)
                                for ((key, label) in engine.peers) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                                        TextButton(onClick = { engine.settings.put(key to ""); tick++ }) { Text("Revoke") }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    // SENDER-SPECIFIC SECTIONS
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text("Paired Hub · " + engine.hubName.ifEmpty { "None" }, style = MaterialTheme.typography.titleSmall)
                                    Text("Pending: ${engine.pending}" + if (engine.lastScan.isNotEmpty()) " · ${engine.lastScan}" else "", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Text("Status: Transferred to Hub ≠ Cloud confirmed (check Hub for cloud state)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (engine.paired) {
                                    OutlinedButton(onClick = {
                                        engine.disconnectHub()
                                        stopService(Intent(this@MainActivity, LinkService::class.java))
                                        nearby = emptyList(); pairingStatus = ""; error = ""; tick++
                                    }) { Text("Disconnect") }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { scan.launch(ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE).setOrientationLocked(false).setBeepEnabled(false)) }) { Text("Scan QR") }
                                OutlinedButton(onClick = { image.launch(arrayOf("image/*")) }) { Text("QR image") }
                            }
                            if (!engine.paired) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = linkInput,
                                        onValueChange = { linkInput = it },
                                        singleLine = true,
                                        placeholder = { Text("6-digit code, code@IP, or link") },
                                        modifier = Modifier.weight(1f)
                                    )
                                    Button(enabled = linkInput.isNotBlank(), onClick = {
                                        val code = linkInput.trim()
                                        runJob { engine.pairWith(code); scope.launch { linkInput = "" } }
                                    }) { Text("Connect") }
                                }
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("Nearby Hubs", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                    TextButton(enabled = !discovering && requestingPin.isEmpty(), onClick = { refreshNearby() }) {
                                        Text(if (discovering) "Searching…" else "Refresh")
                                    }
                                }
                                if (pairingStatus.isNotEmpty()) Text(pairingStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                for (hub in nearby) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Column(Modifier.weight(1f)) {
                                            Text(hub.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(hub.hosts.firstOrNull().orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Button(enabled = requestingPin.isEmpty(), onClick = {
                                            requestingPin = hub.pin
                                            pairingStatus = "Sending request to ${hub.name}…"
                                            error = ""
                                            scope.launch {
                                                try {
                                                    withContext(Dispatchers.IO) {
                                                        engine.requestPairWith(hub) { code ->
                                                            scope.launch { pairingStatus = "Accept on ${hub.name} · Code $code" }
                                                        }
                                                    }
                                                    pairingStatus = ""
                                                } catch (ce: CancellationException) {
                                                    throw ce
                                                } catch (ex: Exception) {
                                                    pairingStatus = ""
                                                    error = ex.message ?: "Connection failed"
                                                } finally {
                                                    requestingPin = ""
                                                    tick++
                                                }
                                            }
                                        }) { Text(if (requestingPin == hub.pin) "Waiting…" else "Connect") }
                                    }
                                }
                            }
                        }
                    }

                    // Trusted Home Wi-Fi Card
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Trusted Home Wi-Fi", style = MaterialTheme.typography.titleSmall)
                            Text("Current SSID: ${AndroidPlatform.currentWifiSsid(this@MainActivity) ?: "Unknown (Android may require Location permission)"}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OutlinedTextField(
                                value = trustedInput,
                                onValueChange = { trustedInput = it },
                                singleLine = true,
                                label = { Text("Trusted SSIDs (comma-separated)") },
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Checkbox(checked = requireTrusted, onCheckedChange = { requireTrusted = it })
                                Text("Restrict auto-sync to listed SSIDs", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                                OutlinedButton(onClick = {
                                    engine.setTrustedSsids(trustedInput.split(',').map { it.trim() }.toSet(), requireTrusted)
                                    infoMsg = "Trusted Wi-Fi rules saved"
                                }) { Text("Save") }
                            }
                        }
                    }
                }

                // Background Reliability Guidance Card
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("Background Setup & Diagnostics", style = MaterialTheme.typography.titleSmall)
                        Text(
                            if (ignoringBattery) "Battery optimization: Unrestricted (OK)" else "Battery optimization: Restricted — allow unrestricted for reliable screen-off sync",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (ignoringBattery) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { AndroidPlatform.openBatteryOptimizationSettings(this@MainActivity) }) { Text("Battery setup") }
                            OutlinedButton(onClick = { AndroidPlatform.openAppNotificationSettings(this@MainActivity) }) { Text("Notifications") }
                            OutlinedButton(onClick = {
                                copyText("Lantern Diagnostic Logs", engine.logs.exportText())
                                infoMsg = "Diagnostic logs copied"
                            }) { Text("Copy logs") }
                        }
                    }
                }

                // Transfer History
                if (history.isNotEmpty()) {
                    Card(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("Recent Activity", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                TextButton(onClick = { engine.clearHistory(); tick++ }) { Text("Clear") }
                            }
                            for (ev in history.take(15)) {
                                Column(Modifier.padding(vertical = 2.dp)) {
                                    Text(
                                        "${timeFmt.format(Date(ev.timestamp))} · ${ev.title}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (ev.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis
                                    )
                                    if (ev.detail.isNotEmpty()) {
                                        Text(ev.detail, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
