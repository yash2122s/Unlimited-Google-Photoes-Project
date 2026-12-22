package dev.lantern.core

import java.io.*
import java.net.*
import java.nio.charset.StandardCharsets
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

const val WEB_DASHBOARD_PORT = 8788

/**
 * Snapshot provided to the embedded HomeDroid-style Local Web Dashboard and JSON API.
 */
data class DashboardSnapshot(
    val version: String,
    val deviceName: String,
    val mode: String,
    val status: String,
    val uptime: String,
    val localIps: List<String>,
    val pairedDevices: List<String>,
    val batteryPercent: Int,
    val charging: Boolean,
    val temperatureC: Double,
    val activeTransfer: TransferProgress,
    val ledgerStats: LedgerStats,
    val storage: StorageSnapshot,
    val cloudCapability: String,
    val cloudLimitation: String,
    val cleanupSchedule: String,
    val nextCleanupAt: Long,
    val lastCleanupAt: Long,
    val autoSyncEnabled: Boolean,
    val lastError: String,
    val history: List<TransferEvent>,
    val cleanupHistory: List<CleanupHistoryEvent>,
    val cpuPercent: Double = -1.0,
    val ramUsedBytes: Long = -1L,
    val ramTotalBytes: Long = -1L,
    val batteryVoltageMv: Int = -1,
    val thermalStatus: String = "NORMAL",
    val connectedSenders: List<String> = emptyList(),
    val enabled: Boolean = true
)

/**
 * HomeDroid-style, zero-CDN, offline-first embedded local web dashboard.
 *
 * Defaults to plain HTTP on port 8788 so users open http://<HUB_LAN_IP>:8788 with
 * zero SSL warnings and zero internet requirements. Supports permanent trusted-device
 * sessions (10-year HttpOnly cookie, hashed server-side, no automatic expiry).
 */
class WebDashboardServer(
    private val port: Int = WEB_DASHBOARD_PORT,
    private val bindLocalOnly: Boolean = false,
    private val accessToken: String,
    private val snapshotProvider: () -> DashboardSnapshot,
    private val ledgerProvider: () -> LedgerStore,
    private val logsProvider: () -> DiagnosticLog,
    private val onRunCleanup: () -> CleanupReport = { CleanupReport(0, 0, 0L, "Unavailable") },
    private val sslIdentity: Identity? = null,
    private val authManager: DashboardAuthManager? = null,
    private val telemetryHistory: TelemetryHistory = TelemetryHistory(),
    private val stagingDirProvider: () -> File? = { null },
    private val onServiceAction: (String, String) -> String = { _, _ -> "Unavailable" },
    private val peersProvider: () -> Map<String, String> = { emptyMap() },
    private val onRevokePeer: (String) -> Unit = {},
    private val onUpdateSettings: (String, String) -> Unit = { _, _ -> },
    private val onCloudConfirm: (String, String) -> Int = { _, _ -> 0 },
    private val onToggleProtect: (String, Boolean) -> Boolean = { _, _ -> false }
) : Closeable {
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "lantern-web").apply { isDaemon = true } }
    private val activeClients = Collections.synchronizedSet(mutableSetOf<Socket>())

    val isRunning: Boolean get() = running.get()

    fun urlHint(lanIp: String? = null): String {
        val scheme = if (sslIdentity != null) "https" else "http"
        val host = if (bindLocalOnly || lanIp.isNullOrBlank()) "127.0.0.1" else lanIp
        return "$scheme://$host:$port"
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val bindAddr = if (bindLocalOnly) InetAddress.getByName("127.0.0.1") else InetAddress.getByName("0.0.0.0")
        val sock: ServerSocket = if (sslIdentity != null) {
            (sslIdentity.server.serverSocketFactory.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, port))
                enabledProtocols = supportedProtocols.filter { it in setOf("TLSv1.2", "TLSv1.3") }.toTypedArray()
            }
        } else {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(bindAddr, port))
            }
        }
        serverSocket = sock
        thread(isDaemon = true, name = "lantern-web-accept") {
            while (running.get()) {
                try {
                    val client = sock.accept()
                    val addr = client.inetAddress
                    val isLan = addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
                        (addr is java.net.Inet6Address && addr.hostAddress?.contains("::ffff:192.168.") == true) ||
                        (addr is java.net.Inet6Address && addr.hostAddress?.contains("::ffff:10.") == true) ||
                        (addr is java.net.Inet6Address && addr.hostAddress?.contains("::ffff:172.") == true)
                    if (!isLan) {
                        runCatching { client.close() }
                        continue
                    }
                    activeClients.add(client)
                    pool.submit {
                        try {
                            handle(client)
                        } catch (_: Exception) {
                        } finally {
                            activeClients.remove(client)
                            runCatching { client.close() }
                        }
                    }
                } catch (_: IOException) {
                    if (!running.get()) break
                }
            }
        }
    }

    override fun close() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        synchronized(activeClients) { activeClients.toList() }.forEach { runCatching { it.close() } }
        pool.shutdownNow()
    }

    private fun jsonEsc(s: String): String = buildString {
        append('"')
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append(String.format("\\u%04x", c.code)) else append(c)
            }
        }
        append('"')
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.isEmpty() || b.isEmpty()) return false
        return MessageDigest.isEqual(a.toByteArray(StandardCharsets.UTF_8), b.toByteArray(StandardCharsets.UTF_8))
    }

    private fun extractToken(headers: Map<String, String>, query: Map<String, String>): String {
        val headerToken = headers["x-lantern-token"].orEmpty()
        if (headerToken.isNotEmpty()) return headerToken
        val authHeader = headers["authorization"].orEmpty()
        if (authHeader.startsWith("Bearer ", true)) return authHeader.drop(7).trim()
        val cookies = headers["cookie"].orEmpty().split(';').map { it.trim() }
        val sessCookie = cookies.firstOrNull { it.startsWith("lantern_session=") }?.removePrefix("lantern_session=").orEmpty()
        if (sessCookie.isNotEmpty()) return sessCookie
        val legacyCookie = cookies.firstOrNull { it.startsWith("lantern_token=") }?.removePrefix("lantern_token=").orEmpty()
        if (legacyCookie.isNotEmpty()) return legacyCookie
        return query["token"].orEmpty()
    }

    private fun authenticate(headers: Map<String, String>, query: Map<String, String>): DashboardSession? {
        val tok = extractToken(headers, query)
        if (tok.isEmpty()) return null
        if (authManager != null) {
            authManager.verifyToken(tok)?.let { return it }
        }
        if (constantTimeEquals(accessToken, tok)) {
            val now = System.currentTimeMillis()
            return DashboardSession("legacy", DashboardRole.ADMIN, "Legacy Token", "", now, now)
        }
        return null
    }

    private fun parseFormOrQuery(body: String): Map<String, String> {
        if (body.isBlank()) return emptyMap()
        return body.split('&').mapNotNull {
            val idx = it.indexOf('=')
            if (idx <= 0) null
            else URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
        }.toMap()
    }

    private fun parseJsonFlat(body: String): Map<String, String> {
        val trimmed = body.trim()
        if (!trimmed.startsWith("{")) return parseFormOrQuery(trimmed)
        val out = LinkedHashMap<String, String>()
        val re = Regex(""""([^"]+)"\s*:\s*(?:"((?:\\.|[^"\\])*)"|([a-zA-Z0-9._-]+))""")
        for (m in re.findAll(trimmed)) {
            val k = m.groupValues[1]
            val v = if (m.groups[2] != null) m.groupValues[2].replace("\\\"", "\"").replace("\\\\", "\\") else m.groupValues[3]
            out[k] = v
        }
        return out
    }

    private fun resolveSafeStagingFile(relPath: String): File? {
        val root = stagingDirProvider() ?: return null
        val rootNorm = root.toPath().toAbsolutePath().normalize()
        val cleanRel = relPath.trimStart('/', '\\')
        if (cleanRel.contains("..")) return null
        val candidate = rootNorm.resolve(cleanRel).normalize()
        if (!candidate.startsWith(rootNorm)) return null
        if (!java.nio.file.Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) return null
        if (java.nio.file.Files.isSymbolicLink(candidate)) return null
        return candidate.toFile()
    }

    private fun handle(client: Socket) {
        client.soTimeout = 15_000
        val reader = BufferedReader(InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8))
        val out = BufferedOutputStream(client.getOutputStream())
        val requestLine = reader.readLine() ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val fullTarget = parts[1]
        val path = fullTarget.substringBefore('?')
        val query = parseFormOrQuery(fullTarget.substringAfter('?', ""))

        val headers = HashMap<String, String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }

        val contentLength = (headers["content-length"]?.toIntOrNull() ?: 0).coerceIn(0, 64 * 1024)
        val body = if (contentLength > 0) {
            val chars = CharArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = reader.read(chars, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            String(chars, 0, read)
        } else ""

        // Public shell assets (zero secrets inside HTML/manifest)
        if (method == "GET" && (path == "/" || path == "/index.html")) {
            val qTok = query["token"].orEmpty()
            val setCookie = if (qTok.isNotEmpty() && constantTimeEquals(accessToken, qTok)) {
                "lantern_session=$qTok; HttpOnly; SameSite=Lax; Path=/; Max-Age=34560000"
            } else null
            sendResponse(out, 200, "OK", "text/html; charset=utf-8", DASHBOARD_HTML.toByteArray(StandardCharsets.UTF_8), setCookie)
            return
        }
        if (method == "GET" && path == "/manifest.json") {
            val manifest = """{"name":"Lantern Home Hub","short_name":"Lantern","start_url":"/","display":"standalone","background_color":"#0b110f","theme_color":"#086650","icons":[]}"""
            sendResponse(out, 200, "OK", "application/manifest+json", manifest.toByteArray(StandardCharsets.UTF_8))
            return
        }

        // Login endpoint (permanent trusted-device cookie: Chrome-compliant 400-day Max-Age with auto-renewal!)
        if (method == "POST" && path == "/api/login") {
            val params = parseJsonFlat(body)
            val password = params["password"].orEmpty()
            val deviceLabel = params["deviceLabel"].orEmpty().ifEmpty {
                headers["user-agent"].orEmpty().take(48).ifEmpty { "Browser" }
            }
            val remoteIp = client.inetAddress.hostAddress?.substringBefore('%').orEmpty()
            val authRes = authManager?.login(password, deviceLabel, remoteIp)
            if (authRes != null) {
                val (rawTok, sess) = authRes
                val cookie = "lantern_session=$rawTok; HttpOnly; SameSite=Lax; Path=/; Max-Age=34560000"
                val json = """{"ok":true,"role":${jsonEsc(sess.role.name)},"sessionId":${jsonEsc(sess.id)},"device":${jsonEsc(sess.deviceLabel)}}"""
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8), setCookie = cookie)
                return
            }
            if (authManager == null && constantTimeEquals(accessToken, password)) {
                val cookie = "lantern_session=$accessToken; HttpOnly; SameSite=Lax; Path=/; Max-Age=34560000"
                sendResponse(out, 200, "OK", "application/json", """{"ok":true,"role":"ADMIN","sessionId":"legacy"}""".toByteArray(StandardCharsets.UTF_8), setCookie = cookie)
                return
            }
            sendResponse(out, 401, "Unauthorized", "application/json", """{"error":"Incorrect password"}""".toByteArray(StandardCharsets.UTF_8))
            return
        }

        if (method == "POST" && path == "/api/logout") {
            val tok = extractToken(headers, query)
            authManager?.revokeByToken(tok)
            val clearCookie = "lantern_session=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0"
            sendResponse(out, 200, "OK", "application/json", """{"ok":true}""".toByteArray(StandardCharsets.UTF_8), setCookie = clearCookie)
            return
        }

        // Everything below requires valid permanent session or legacy token
        val session = authenticate(headers, query)
        if (session == null) {
            sendResponse(out, 401, "Unauthorized", "application/json", """{"error":"Login required"}""".toByteArray(StandardCharsets.UTF_8))
            return
        }
        val isAdmin = session.role == DashboardRole.ADMIN
        val activeTok = extractToken(headers, query)
        val renewCookie = if (activeTok.isNotEmpty()) "lantern_session=$activeTok; HttpOnly; SameSite=Lax; Path=/; Max-Age=34560000" else null

        when {
            method == "GET" && path == "/api/me" -> {
                val json = """{"ok":true,"role":${jsonEsc(session.role.name)},"sessionId":${jsonEsc(session.id)},"device":${jsonEsc(session.deviceLabel)},"hasViewer":${authManager?.hasViewerAccount ?: false}}"""
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8), setCookie = renewCookie)
            }
            method == "GET" && path == "/api/health" -> {
                val s = snapshotProvider()
                val json = """{"ok":true,"version":${jsonEsc(s.version)},"mode":${jsonEsc(s.mode)},"uptime":${jsonEsc(s.uptime)},"ledgerRecovered":${ledgerProvider().recoveredFromBackup}}"""
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/overview" -> {
                sendResponse(out, 200, "OK", "application/json", buildOverviewJson(snapshotProvider()).toByteArray(StandardCharsets.UTF_8), setCookie = renewCookie)
            }
            method == "GET" && path == "/api/metrics" -> {
                val wMs = when (query["window"]?.lowercase()) {
                    "1m" -> 60_000L
                    "5m" -> 300_000L
                    "1h" -> 3_600_000L
                    "24h" -> 86_400_000L
                    "7d" -> 7L * 86_400_000L
                    "30d" -> 30L * 86_400_000L
                    else -> 3_600_000L
                }
                val samples = telemetryHistory.window(wMs).joinToString(",") { sm ->
                    """{"ts":${sm.timestamp},"cpu":${sm.cpuPercent},"ram":${sm.ramPercent},"bat":${sm.batteryPercent},"temp":${sm.temperatureC},"bps":${sm.speedBps},"stor":${sm.storageUsedPercent}}"""
                }
                sendResponse(out, 200, "OK", "application/json", """{"samples":[$samples]}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/devices" -> {
                val snap = snapshotProvider()
                val items = peersProvider().entries.joinToString(",") { (k, label) ->
                    val active = snap.connectedSenders.any { it.startsWith(label, ignoreCase = true) }
                    """{"key":${jsonEsc(k)},"name":${jsonEsc(label)},"online":$active}"""
                }
                sendResponse(out, 200, "OK", "application/json", """{"devices":[$items]}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/devices/revoke" -> {
                if (!isAdmin) return sendForbidden(out)
                val key = parseJsonFlat(body)["key"].orEmpty()
                if (key.startsWith("peer.")) onRevokePeer(key)
                sendResponse(out, 200, "OK", "application/json", """{"ok":true}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/ledger" -> {
                val q = query["q"].orEmpty().lowercase()
                val stateFilter = query["state"].orEmpty().uppercase()
                val limit = (query["limit"]?.toIntOrNull() ?: 250).coerceIn(1, 1000)
                val records = ledgerProvider().allRecords().filter { r ->
                    (q.isEmpty() || r.originalFilename.lowercase().contains(q) || r.sha256.startsWith(q) || r.sourceDeviceId.lowercase().contains(q)) &&
                        (stateFilter.isEmpty() || r.state.name == stateFilter)
                }.take(limit)
                val items = records.joinToString(",") { r ->
                    """{"id":${jsonEsc(r.id)},"sha256":${jsonEsc(r.sha256)},"name":${jsonEsc(r.originalFilename)},"size":${r.sizeBytes},"mime":${jsonEsc(r.mimeType)},"device":${jsonEsc(r.sourceDeviceId)},"state":${jsonEsc(r.state.name)},"cloudStatus":${jsonEsc(r.cloudStatus.name)},"cleanupStatus":${jsonEsc(r.cleanupStatus.name)},"dest":${jsonEsc(r.cloudDestinationId)},"protected":${r.isProtected},"error":${jsonEsc(r.lastError)},"ts":${maxOf(r.transferCompletedAt, r.modifiedTimestamp)}}"""
                }
                sendResponse(out, 200, "OK", "application/json", """{"records":[$items]}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/ledger.csv" -> {
                val csv = ledgerProvider().exportCsv()
                sendResponse(out, 200, "OK", "text/csv; charset=utf-8", csv.toByteArray(StandardCharsets.UTF_8), extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"lantern-ledger.csv\""))
            }
            method == "GET" && path == "/api/gallery" -> {
                val q = query["q"].orEmpty().lowercase()
                val limit = (query["limit"]?.toIntOrNull() ?: 120).coerceIn(1, 500)
                val root = stagingDirProvider()
                val rootNorm = root?.toPath()?.toAbsolutePath()?.normalize()
                val items = ledgerProvider().allRecords().filter { r ->
                    q.isEmpty() || r.originalFilename.lowercase().contains(q) || r.sourceDeviceId.lowercase().contains(q)
                }.take(limit).map { r ->
                    val localFile = r.localStagingPath.takeIf { it.isNotEmpty() }?.let { File(it) }
                    val available = localFile != null && localFile.isFile && rootNorm != null && localFile.toPath().toAbsolutePath().normalize().startsWith(rootNorm)
                    val relPath = if (available) rootNorm!!.relativize(localFile!!.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/') else ""
                    """{"name":${jsonEsc(r.originalFilename)},"size":${r.sizeBytes},"mime":${jsonEsc(r.mimeType)},"device":${jsonEsc(r.sourceDeviceId)},"cloudStatus":${jsonEsc(r.cloudStatus.name)},"cleanupStatus":${jsonEsc(r.cleanupStatus.name)},"protected":${r.isProtected},"localAvailable":$available,"relPath":${jsonEsc(relPath)},"ts":${maxOf(r.transferCompletedAt, r.modifiedTimestamp)}}"""
                }.joinToString(",")
                sendResponse(out, 200, "OK", "application/json", """{"items":[$items]}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/files" -> {
                val rel = query["dir"].orEmpty()
                val q = query["q"].orEmpty().lowercase()
                val target = if (rel.isEmpty()) stagingDirProvider() else resolveSafeStagingFile(rel)
                if (target == null || !target.isDirectory) {
                    sendResponse(out, 200, "OK", "application/json", """{"dir":${jsonEsc(rel)},"entries":[]}""".toByteArray(StandardCharsets.UTF_8))
                } else {
                    val rootNorm = stagingDirProvider()!!.toPath().toAbsolutePath().normalize()
                    val children = target.listFiles().orEmpty()
                        .filter { !it.name.startsWith(".lantern-volume-") }
                        .filter { q.isEmpty() || it.name.lowercase().contains(q) }
                        .sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
                        .take(500)
                        .joinToString(",") { f ->
                            val rPath = rootNorm.relativize(f.toPath().toAbsolutePath().normalize()).toString().replace('\\', '/')
                            """{"name":${jsonEsc(f.name)},"relPath":${jsonEsc(rPath)},"dir":${f.isDirectory},"size":${if (f.isDirectory) 0L else f.length()},"modified":${f.lastModified()},"mime":${jsonEsc(if (f.isDirectory) "inode/directory" else inferMimeType(f.name))}}"""
                        }
                    sendResponse(out, 200, "OK", "application/json", """{"dir":${jsonEsc(rel)},"entries":[$children]}""".toByteArray(StandardCharsets.UTF_8))
                }
            }
            method == "GET" && path == "/api/media" -> {
                val rel = query["path"].orEmpty()
                val file = resolveSafeStagingFile(rel)
                if (file == null || !file.isFile) {
                    sendResponse(out, 404, "Not Found", "application/json", """{"error":"Local copy unavailable"}""".toByteArray(StandardCharsets.UTF_8))
                } else {
                    serveMediaFile(out, file, headers["range"], query["download"] == "1")
                }
            }
            method == "GET" && path == "/api/logs" -> {
                val logs = logsProvider().snapshot(300).joinToString(",") { e ->
                    """{"ts":${e.timestamp},"level":${jsonEsc(e.level)},"tag":${jsonEsc(e.tag)},"msg":${jsonEsc(e.message)}}"""
                }
                val text = logsProvider().exportText()
                sendResponse(out, 200, "OK", "application/json", """{"entries":[$logs],"text":${jsonEsc(text)}}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/logs/download" -> {
                val text = logsProvider().exportText()
                sendResponse(out, 200, "OK", "text/plain; charset=utf-8", text.toByteArray(StandardCharsets.UTF_8), extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"lantern-diagnostics.log\""))
            }
            method == "POST" && path == "/api/logs/clear" -> {
                if (!isAdmin) return sendForbidden(out)
                logsProvider().clear()
                sendResponse(out, 200, "OK", "application/json", """{"ok":true}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/cleanup/run" -> {
                if (!isAdmin) return sendForbidden(out)
                val report = onRunCleanup()
                val json = """{"deleted":${report.deleted},"skipped":${report.skipped},"bytesReclaimed":${report.bytesReclaimed},"blockedReason":${jsonEsc(report.blockedReason)}}"""
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/cloud/confirm" -> {
                if (!isAdmin) return sendForbidden(out)
                val params = parseJsonFlat(body)
                val sha = params["sha256"].orEmpty()
                val note = params["note"].orEmpty().ifEmpty { "Confirmed via Web Dashboard" }
                val count = if (sha.isNotEmpty()) onCloudConfirm(sha, note) else 0
                sendResponse(out, 200, "OK", "application/json", """{"ok":true,"confirmed":$count}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/cloud/protect" -> {
                if (!isAdmin) return sendForbidden(out)
                val params = parseJsonFlat(body)
                val sha = params["sha256"].orEmpty()
                val protect = params["protect"] == "true" || params["protect"] == "1"
                val ok = if (sha.isNotEmpty()) onToggleProtect(sha, protect) else false
                sendResponse(out, 200, "OK", "application/json", """{"ok":$ok}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path.startsWith("/api/service/") -> {
                if (!isAdmin) return sendForbidden(out)
                val segs = path.removePrefix("/api/service/").split('/')
                val msg = if (segs.size == 2) onServiceAction(segs[0], segs[1]) else "Invalid service action"
                sendResponse(out, 200, "OK", "application/json", """{"ok":true,"message":${jsonEsc(msg)}}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/settings" -> {
                if (!isAdmin) return sendForbidden(out)
                val params = parseJsonFlat(body)
                for ((k, v) in params) onUpdateSettings(k, v)
                sendResponse(out, 200, "OK", "application/json", """{"ok":true}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/sessions" -> {
                val list = authManager?.listSessions().orEmpty().joinToString(",") { s ->
                    """{"id":${jsonEsc(s.id)},"role":${jsonEsc(s.role.name)},"device":${jsonEsc(s.deviceLabel)},"ip":${jsonEsc(s.ip)},"createdAt":${s.createdAt},"lastSeenAt":${s.lastSeenAt},"current":${s.id == session.id}}"""
                }
                sendResponse(out, 200, "OK", "application/json", """{"sessions":[$list]}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/sessions/revoke" -> {
                if (!isAdmin) return sendForbidden(out)
                val id = parseJsonFlat(body)["id"].orEmpty()
                val ok = authManager?.revokeById(id) ?: false
                sendResponse(out, 200, "OK", "application/json", """{"ok":$ok}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/sessions/logout-all" -> {
                if (!isAdmin) return sendForbidden(out)
                authManager?.revokeAllSessions()
                val clearCookie = "lantern_session=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0"
                sendResponse(out, 200, "OK", "application/json", """{"ok":true}""".toByteArray(StandardCharsets.UTF_8), setCookie = clearCookie)
            }
            method == "POST" && path == "/api/security/password" -> {
                if (!isAdmin) return sendForbidden(out)
                val newPw = parseJsonFlat(body)["password"].orEmpty()
                runCatching {
                    authManager?.changeAdminPassword(newPw) ?: error("Auth manager unavailable")
                    val clearCookie = "lantern_session=; HttpOnly; SameSite=Lax; Path=/; Max-Age=0"
                    sendResponse(out, 200, "OK", "application/json", """{"ok":true,"reloginRequired":true}""".toByteArray(StandardCharsets.UTF_8), setCookie = clearCookie)
                }.onFailure {
                    sendResponse(out, 400, "Bad Request", "application/json", """{"error":${jsonEsc(it.message ?: "Invalid password")}}""".toByteArray(StandardCharsets.UTF_8))
                }
            }
            method == "POST" && path == "/api/security/viewer-password" -> {
                if (!isAdmin) return sendForbidden(out)
                val newPw = parseJsonFlat(body)["password"].orEmpty()
                runCatching {
                    authManager?.setViewerPassword(newPw) ?: error("Auth manager unavailable")
                    sendResponse(out, 200, "OK", "application/json", """{"ok":true}""".toByteArray(StandardCharsets.UTF_8))
                }.onFailure {
                    sendResponse(out, 400, "Bad Request", "application/json", """{"error":${jsonEsc(it.message ?: "Invalid password")}}""".toByteArray(StandardCharsets.UTF_8))
                }
            }
            method == "GET" && path == "/api/events" -> {
                val header = "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\nX-Content-Type-Options: nosniff\r\n\r\n"
                out.write(header.toByteArray(StandardCharsets.UTF_8))
                out.flush()
                client.soTimeout = 0
                while (running.get()) {
                    val data = "data: ${buildOverviewJson(snapshotProvider())}\n\n"
                    out.write(data.toByteArray(StandardCharsets.UTF_8))
                    out.flush()
                    Thread.sleep(1500)
                }
            }
            else -> sendResponse(out, 404, "Not Found", "application/json", """{"error":"Not found"}""".toByteArray(StandardCharsets.UTF_8))
        }
    }

    private fun serveMediaFile(out: OutputStream, file: File, rangeHeader: String?, download: Boolean) {
        val total = file.length()
        val mime = inferMimeType(file.name)
        val disp = if (download) "attachment; filename=\"${file.name.replace("\"", "_")}\"" else "inline"
        var start = 0L
        var end = (total - 1L).coerceAtLeast(0L)
        val isPartial = rangeHeader != null && rangeHeader.startsWith("bytes=")
        if (isPartial) {
            val spec = rangeHeader!!.removePrefix("bytes=").substringBefore(',')
            val s = spec.substringBefore('-').trim()
            val e = spec.substringAfter('-', "").trim()
            if (s.isNotEmpty()) start = s.toLongOrNull()?.coerceIn(0L, end) ?: 0L
            if (e.isNotEmpty()) end = e.toLongOrNull()?.coerceIn(start, total - 1L) ?: end
        }
        val length = (end - start + 1L).coerceAtLeast(0L)
        val sb = StringBuilder()
        if (isPartial) sb.append("HTTP/1.1 206 Partial Content\r\n") else sb.append("HTTP/1.1 200 OK\r\n")
        sb.append("Content-Type: $mime\r\n")
        sb.append("Content-Length: $length\r\n")
        sb.append("Accept-Ranges: bytes\r\n")
        if (isPartial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
        sb.append("Content-Disposition: $disp\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var left = length
            while (left > 0L) {
                val n = raf.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                left -= n
            }
        }
        out.flush()
    }

    private fun buildOverviewJson(s: DashboardSnapshot): String {
        val t = s.activeTransfer
        val l = s.ledgerStats
        val st = s.storage
        val ips = s.localIps.joinToString(",") { jsonEsc(it) }
        val devs = s.pairedDevices.joinToString(",") { jsonEsc(it) }
        val connected = s.connectedSenders.joinToString(",") { jsonEsc(it) }
        val hist = s.history.take(25).joinToString(",") {
            """{"ts":${it.timestamp},"title":${jsonEsc(it.title)},"detail":${jsonEsc(it.detail)},"ok":${it.ok}}"""
        }
        val cleanHist = s.cleanupHistory.take(15).joinToString(",") {
            """{"ts":${it.timestamp},"deleted":${it.filesDeleted},"reclaimed":${it.bytesReclaimed},"skipped":${it.filesSkipped},"reason":${jsonEsc(it.reason)}}"""
        }
        return """{
            "version":${jsonEsc(s.version)},
            "deviceName":${jsonEsc(s.deviceName)},
            "mode":${jsonEsc(s.mode)},
            "status":${jsonEsc(s.status)},
            "enabled":${s.enabled},
            "uptime":${jsonEsc(s.uptime)},
            "localIps":[$ips],
            "pairedDevices":[$devs],
            "connectedSenders":[$connected],
            "batteryPercent":${s.batteryPercent},
            "charging":${s.charging},
            "temperatureC":${s.temperatureC},
            "cpuPercent":${s.cpuPercent},
            "ramUsedBytes":${s.ramUsedBytes},
            "ramTotalBytes":${s.ramTotalBytes},
            "batteryVoltageMv":${s.batteryVoltageMv},
            "thermalStatus":${jsonEsc(s.thermalStatus)},
            "autoSyncEnabled":${s.autoSyncEnabled},
            "cloudCapability":${jsonEsc(s.cloudCapability)},
            "cloudLimitation":${jsonEsc(s.cloudLimitation)},
            "cleanupSchedule":${jsonEsc(s.cleanupSchedule)},
            "nextCleanupAt":${s.nextCleanupAt},
            "lastCleanupAt":${s.lastCleanupAt},
            "lastError":${jsonEsc(s.lastError)},
            "transfer":{"active":${t.active},"file":${jsonEsc(t.file)},"bytes":${t.fileBytes},"total":${t.fileTotal},"bps":${t.bytesPerSec},"mbps":${jsonEsc(formatMbps(t.bytesPerSec))},"eta":${t.etaSeconds},"done":${t.filesDone},"filesTotal":${t.filesTotal}},
            "ledger":{"unique":${l.totalUnique},"transferred":${l.totalTransferred},"skipped":${l.duplicateSkipped},"receivedBytes":${l.totalDataReceivedBytes},"cloudVerified":${l.cloudVerified},"pendingCloud":${l.pendingCloudVerification},"unknownCloud":${l.unknownCloudStatus},"failed":${l.failedBackups},"cleaned":${l.filesCleaned},"reclaimedBytes":${l.storageReclaimedBytes},"protected":${l.protectedFiles},"eligible":${l.cleanupEligible}},
            "storage":{"total":${st.totalBytes},"used":${st.usedBytes},"available":${st.availableBytes},"reserved":${st.reservedBytes},"pendingBytes":${st.pendingBackupBytes},"eligibleBytes":${st.cleanupEligibleBytes},"pressure":${jsonEsc(st.pressure.name)}},
            "history":[$hist],
            "cleanupHistory":[$cleanHist]
        }""".trimIndent().replace("\n", "")
    }

    private fun sendForbidden(out: OutputStream) {
        sendResponse(out, 403, "Forbidden", "application/json", """{"error":"Admin permission required"}""".toByteArray(StandardCharsets.UTF_8))
    }

    private fun sendResponse(
        out: OutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray,
        setCookie: String? = null,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${body.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("X-Content-Type-Options: nosniff\r\n")
        sb.append("Connection: close\r\n")
        if (setCookie != null) sb.append("Set-Cookie: $setCookie\r\n")
        for ((k, v) in extraHeaders) sb.append("$k: $v\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
        out.write(body)
        out.flush()
    }

    companion object {
        // HomeDroid-style self-contained offline dashboard (no CDN, no HTTPS warnings, permanent cookie login)
        private val DASHBOARD_HTML = """
<!doctype html>
<html lang="en" data-theme="dark">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="theme-color" content="#0b110f">
<link rel="manifest" href="/manifest.json">
<title>Lantern Hub — Home Server Control Panel</title>
<style>
:root{--bg:#0b110f;--side:#101916;--card:#141f1b;--fg:#e6f2ec;--mut:#8ba398;--acc:#2cc5a0;--acc2:#086650;--bdr:#21332c;--ok:#22c55e;--warn:#f59e0b;--err:#ef4444;--info:#3b82f6;--skip:#a855f7}
[data-theme="amoled"]{--bg:#000;--side:#050505;--card:#0a0d0b;--bdr:#1a241f}
[data-theme="light"]{--bg:#f2f6f3;--side:#ffffff;--card:#ffffff;--fg:#14211b;--mut:#556b61;--acc:#086650;--bdr:#d8e3dc}
*{box-sizing:border-box}html,body{height:100%;margin:0;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:var(--bg);color:var(--fg)}
.app{display:flex;min-height:100vh}
.sidebar{width:248px;background:var(--side);border-right:1px solid var(--bdr);padding:14px 10px;display:flex;flex-direction:column;gap:4px;transition:width .2s;flex-shrink:0;position:sticky;top:0;height:100vh;overflow-y:auto}
.sidebar.collapsed{width:64px}.sidebar.collapsed .lbl,.sidebar.collapsed .brand-sub{display:none}
.brand{padding:8px 10px 14px;border-bottom:1px solid var(--bdr);margin-bottom:8px}.brand h1{margin:0;font-size:18px;display:flex;align-items:center;gap:8px}.brand-sub{font-size:11px;color:var(--mut);margin-top:2px}
.nav{display:flex;align-items:center;gap:10px;padding:9px 11px;border-radius:10px;cursor:pointer;color:var(--mut);font-size:13px;border:1px solid transparent;transition:all .15s}
.nav:hover{background:rgba(44,197,160,.08);color:var(--fg)}.nav.active{background:rgba(44,197,160,.15);color:var(--acc);border-color:rgba(44,197,160,.3);font-weight:600}
.content{flex:1;min-width:0;display:flex;flex-direction:column}
.topbar{display:flex;align-items:center;justify-content:space-between;gap:10px;padding:12px 18px;border-bottom:1px solid var(--bdr);background:var(--side);flex-wrap:wrap;position:sticky;top:0;z-index:10}
.page{padding:18px;max-width:1360px;width:100%;margin:0 auto;display:grid;gap:14px}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(190px,1fr));gap:12px}
.grid2{display:grid;grid-template-columns:repeat(auto-fit,minmax(320px,1fr));gap:12px}
.card{background:var(--card);border:1px solid var(--bdr);border-radius:14px;padding:15px}
.k{font-size:11px;text-transform:uppercase;letter-spacing:.05em;color:var(--mut)}.v{font-size:22px;font-weight:700;margin-top:4px}.sub{font-size:12px;color:var(--mut);margin-top:4px}
.bar{height:8px;background:var(--bdr);border-radius:99px;overflow:hidden;margin-top:8px}.bar>i{display:block;height:100%;background:linear-gradient(90deg,var(--acc2),var(--acc));transition:width .35s}
.row{display:flex;align-items:center;gap:8px;flex-wrap:wrap}.between{justify-content:space-between}
button,input,select{font:inherit;font-size:13px;padding:7px 11px;border-radius:9px;border:1px solid var(--bdr);background:var(--card);color:var(--fg)}
button{cursor:pointer}button:hover{border-color:var(--acc)}button.primary{background:var(--acc2);color:#fff;border-color:var(--acc2)}button.danger{color:var(--err);border-color:rgba(239,68,68,.4)}
.chip{padding:4px 10px;border-radius:99px;font-size:11px;border:1px solid var(--bdr);cursor:pointer;color:var(--mut)}.chip.active{background:rgba(44,197,160,.16);color:var(--acc);border-color:var(--acc)}
.dot{display:inline-block;width:8px;height:8px;border-radius:50%;margin-right:6px}.ok{background:var(--ok)}.warn{background:var(--warn)}.err{background:var(--err)}.info{background:var(--info)}.skip{background:var(--skip)}
.banner{padding:11px 14px;border-radius:12px;border:1px solid rgba(245,158,11,.35);background:rgba(245,158,11,.1);font-size:13px}
table{width:100%;border-collapse:collapse;font-size:13px}th,td{padding:8px 10px;border-bottom:1px solid var(--bdr);text-align:left}th{font-size:11px;text-transform:uppercase;color:var(--mut)}
pre{background:#060908;color:#b8e5cf;padding:12px;border-radius:10px;max-height:380px;overflow:auto;font-size:12px;margin:0;white-space:pre-wrap}
.gallery{display:grid;grid-template-columns:repeat(auto-fill,minmax(160px,1fr));gap:10px}
.tile{border:1px solid var(--bdr);border-radius:12px;overflow:hidden;background:var(--card);cursor:pointer}
.tile img{width:100%;height:120px;object-fit:cover;display:block;background:#09100d}
.tile .meta{padding:8px;font-size:11px}
.pipe{display:flex;gap:8px;flex-wrap:wrap;align-items:center}
.stage{padding:8px 12px;border-radius:10px;border:1px solid var(--bdr);font-size:12px;background:var(--side)}
.login-wrap{min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px}
.login-card{width:100%;max-width:380px;background:var(--card);border:1px solid var(--bdr);border-radius:16px;padding:26px;display:grid;gap:14px}
.hidden{display:none!important}
.kiosk .sidebar,.kiosk .topbar{display:none!important}
.modal{position:fixed;inset:0;background:rgba(0,0,0,.85);display:flex;align-items:center;justify-content:center;z-index:50;padding:20px}
.modal img,.modal video{max-width:92vw;max-height:82vh;border-radius:12px}
@media(max-width:820px){.sidebar{position:fixed;left:-260px;z-index:30}.sidebar.open{left:0;width:248px}.sidebar.collapsed{width:248px}}
</style>
</head>
<body>
<div id="loginView" class="login-wrap hidden">
  <div class="login-card">
    <div><h2 style="margin:0">Lantern Hub v2.1</h2><div class="sub">Trusted Home LAN Control Panel</div></div>
    <input id="pwInput" type="password" placeholder="Admin or Viewer password" onkeydown="if(event.key==='Enter')doLogin()">
    <input id="devLabel" placeholder="Device name (e.g. Yash Laptop)">
    <button class="primary" onclick="doLogin()">Sign In Permanently</button>
    <div id="loginErr" style="color:var(--err);font-size:12px"></div>
    <div class="sub">Stay logged in permanently on this browser until you log out, clear cookies, or change the password.</div>
  </div>
</div>

<div id="appView" class="app hidden">
  <aside id="sidebar" class="sidebar">
    <div class="brand"><h1><span>🏮</span><span class="lbl">Lantern Hub</span></h1><div class="brand-sub">v2.1 · Home Server Panel</div></div>
    <div id="navList"></div>
  </aside>
  <div class="content">
    <div class="topbar">
      <div class="row">
        <button onclick="toggleSidebar()">☰</button>
        <strong id="pageTitle">Overview</strong>
        <span class="sub" id="topMeta">—</span>
      </div>
      <div class="row">
        <select id="themeSel" onchange="setTheme(this.value)">
          <option value="dark">Dark</option><option value="amoled">AMOLED</option><option value="light">Light</option>
        </select>
        <select id="langSel" onchange="setLang(this.value)">
          <option value="en">EN</option><option value="te">తెలుగు</option>
        </select>
        <button onclick="toggleKiosk()" title="Kiosk mode">⛶</button>
        <button class="danger" onclick="doLogout()">Logout</button>
      </div>
    </div>
    <div id="pageContent" class="page"></div>
  </div>
</div>

<div id="mediaModal" class="modal hidden" onclick="if(event.target===this)this.classList.add('hidden')">
  <div style="text-align:center"><div id="modalBody"></div><div class="row" style="justify-content:center;margin-top:10px"><a id="modalDl" target="_blank"><button class="primary">Download Original</button></a><button onclick="document.getElementById('mediaModal').classList.add('hidden')">Close</button></div></div>
</div>

<script>
const I18N={
  en:{overview:"Overview",devices:"Devices",transfers:"Live Transfers",gallery:"Gallery",files:"File Manager",cloud:"Cloud Backup",ledger:"Backup Memory",cleanup:"Smart Cleanup",battery:"Battery Guard",analytics:"Analytics",network:"Network",automation:"Automation",logs:"Live Logs",security:"Security",settings:"Settings"},
  te:{overview:"అవలోకనం",devices:"పరికరాలు",transfers:"లైవ్ ట్రాన్స్‌ఫర్లు",gallery:"గ్యాలరీ",files:"ఫైల్ మేనేజర్",cloud:"క్లౌడ్ బ్యాకప్",ledger:"బ్యాకప్ మెమరీ",cleanup:"స్మార్ట్ క్లీనప్",battery:"బ్యాటరీ గార్డ్",analytics:"విశ్లేషణలు",network:"నెట్‌వర్క్",automation:"ఆటోమేషన్",logs:"లైవ్ లాగ్స్",security:"భద్రత",settings:"సెట్టింగ్స్"}
};
const NAV=[
  ["overview","🏠"],["devices","📱"],["transfers","🔄"],["gallery","🖼️"],["files","📁"],
  ["cloud","☁️"],["ledger","🧠"],["cleanup","🧹"],["battery","🔋"],["analytics","📊"],
  ["network","🌐"],["automation","⚙️"],["logs","📜"],["security","🔐"],["settings","🛠️"]
];
let state={tab:"overview",lang:localStorage.getItem("lantern_lang")||"en",theme:localStorage.getItem("lantern_theme")||"dark",role:"ADMIN",data:null,win:"1h",metrics:[],pauseLogs:false,lastLogText:"",dir:""};
const fmt=b=>{if(!b||b<0)return"—";if(b===0)return"0 B";const u=["B","KB","MB","GB","TB"];let i=0;while(b>=1024&&i<u.length-1){b/=1024;i++}return b.toFixed(i>1?2:1)+" "+u[i]};
const fmtTime=ts=>ts?new Date(ts).toLocaleString():"—";
function esc(s){return String(s||"").replace(/&/g,"&amp;").replace(/</g,"&lt;").replace(/>/g,"&gt;").replace(/"/g,"&quot;");}
function setTheme(t){state.theme=t;localStorage.setItem("lantern_theme",t);document.documentElement.setAttribute("data-theme",t);document.getElementById("themeSel").value=t;}
function setLang(l){state.lang=l;localStorage.setItem("lantern_lang",l);document.getElementById("langSel").value=l;renderNav();renderPage();}
function toggleSidebar(){const s=document.getElementById("sidebar");if(window.innerWidth<=820)s.classList.toggle("open");else s.classList.toggle("collapsed");}
function toggleKiosk(){document.body.classList.toggle("kiosk");if(document.body.classList.contains("kiosk")){document.documentElement.requestFullscreen?.();}else{document.exitFullscreen?.();}}
function renderNav(){
  const labels=I18N[state.lang]||I18N.en;
  document.getElementById("navList").innerHTML=NAV.map(n=>"<div class='nav"+(state.tab===n[0]?" active":"")+"' onclick=\"go('"+n[0]+"')\"><span>"+n[1]+"</span><span class='lbl'>"+(labels[n[0]]||n[0])+"</span></div>").join("");
  document.getElementById("pageTitle").textContent=(labels[state.tab]||state.tab);
}
function go(tab){state.tab=tab;if(window.innerWidth<=820)document.getElementById("sidebar").classList.remove("open");renderNav();renderPage();if(tab==="ledger")loadLedger();if(tab==="logs")loadLogs();if(tab==="gallery")loadGallery();if(tab==="files")loadFiles(state.dir);if(tab==="security")loadSessions();if(tab==="devices")loadDevices();if(tab==="analytics"||tab==="overview"||tab==="network"||tab==="battery")loadMetrics();}
let es=null;
async function checkAuth(){
  setTheme(state.theme);document.getElementById("langSel").value=state.lang;
  const r=await fetch("/api/me");
  if(!r.ok){document.getElementById("loginView").classList.remove("hidden");document.getElementById("appView").classList.add("hidden");return;}
  const me=await r.json();state.role=me.role;
  document.getElementById("loginView").classList.add("hidden");
  document.getElementById("appView").classList.remove("hidden");
  renderNav();
  const ov=await fetch("/api/overview");if(ov.ok){state.data=await ov.json();renderPage();}
  loadMetrics();
  if(es)es.close();
  es=new EventSource("/api/events");
  es.onmessage=e=>{state.data=JSON.parse(e.data);updateTopMeta();if(["overview","transfers","battery","cloud","automation","network"].includes(state.tab))renderPage();};
}
async function doLogin(){
  const pw=document.getElementById("pwInput").value;
  const dl=document.getElementById("devLabel").value||navigator.userAgent.slice(0,32);
  const r=await fetch("/api/login",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({password:pw,deviceLabel:dl})});
  if(r.ok){document.getElementById("loginErr").textContent="";checkAuth();}
  else{const d=await r.json().catch(()=>({error:"Login failed"}));document.getElementById("loginErr").textContent=d.error||"Incorrect password";}
}
async function doLogout(){await fetch("/api/logout",{method:"POST"});if(es)es.close();checkAuth();}
function updateTopMeta(){const d=state.data;if(!d)return;document.getElementById("topMeta").textContent=d.deviceName+" · "+(d.localIps[0]||"no IP")+" · uptime "+d.uptime+" · "+state.role;}
function svgLine(arr,key,color,maxOverride){
  if(!arr.length)return"<div class='sub'>Collecting live telemetry…</div>";
  const vals=arr.map(x=>Math.max(0,Number(x[key])||0));
  const max=maxOverride||Math.max(1,...vals);
  const pts=vals.map((v,i)=>((vals.length===1?0:i*(580/(vals.length-1))))+","+(78-(v/max)*68)).join(" ");
  return"<svg viewBox='0 0 580 86' style='width:100%;height:82px'><polyline fill='none' stroke='"+color+"' stroke-width='2.2' points='"+pts+"'/></svg>";
}
function timeChips(){
  return["1m","5m","1h","24h","7d","30d"].map(w=>"<span class='chip"+(state.win===w?" active":"")+"' onclick=\"state.win='"+w+"';loadMetrics()\">"+w.toUpperCase()+"</span>").join(" ");
}
async function loadMetrics(){const r=await fetch("/api/metrics?window="+state.win);if(r.ok){const d=await r.json();state.metrics=d.samples||[];if(["overview","analytics","network","battery"].includes(state.tab))renderPage();}}
async function svc(name,action){const r=await fetch("/api/service/"+name+"/"+action,{method:"POST"});const d=await r.json().catch(()=>({}));alert(d.message||d.error||"Done");}
function renderPage(){
  const d=state.data;const el=document.getElementById("pageContent");if(!d){el.innerHTML="<div class='card'>Loading…</div>";return;}
  updateTopMeta();
  const ramPct=d.ramTotalBytes>0?Math.round(100*d.ramUsedBytes/d.ramTotalBytes):0;
  const stPct=d.storage.total>0?Math.round(100*d.storage.used/d.storage.total):0;
  const isAdm=state.role==="ADMIN";
  if(state.tab==="overview"){
    el.innerHTML=
      "<div class='banner'><b>Cloud Verification ["+esc(d.cloudCapability)+"]:</b> "+esc(d.cloudLimitation)+"</div>"+
      "<div class='grid'>"+
        "<div class='card'><div class='k'>Server</div><div class='v'><span class='dot "+(d.enabled?"ok":"warn")+"'></span>"+(d.enabled?"Online":"Paused")+"</div><div class='sub'>"+esc(d.deviceName)+" · "+esc(d.uptime)+"</div></div>"+
        "<div class='card'><div class='k'>CPU / RAM</div><div class='v'>"+(d.cpuPercent>=0?d.cpuPercent.toFixed(0)+"%":"—")+"</div><div class='sub'>RAM: "+(d.ramTotalBytes>0?fmt(d.ramUsedBytes)+" / "+fmt(d.ramTotalBytes)+" ("+ramPct+"%)":"N/A")+"</div></div>"+
        "<div class='card'><div class='k'>Battery</div><div class='v'>"+(d.batteryPercent>=0?d.batteryPercent+"%":"—")+(d.charging?" ⚡":"")+"</div><div class='sub'>Temp: "+d.temperatureC.toFixed(1)+"°C · "+esc(d.thermalStatus)+"</div></div>"+
        "<div class='card'><div class='k'>Internal Storage</div><div class='v'>"+fmt(d.storage.available)+"</div><div class='bar'><i style='width:"+stPct+"%'></i></div><div class='sub'>"+fmt(d.storage.used)+" / "+fmt(d.storage.total)+" · "+esc(d.storage.pressure)+"</div></div>"+
        "<div class='card'><div class='k'>Unique Backups</div><div class='v'>"+d.ledger.unique+"</div><div class='sub'>"+d.ledger.skipped+" skipped · "+fmt(d.ledger.receivedBytes)+"</div></div>"+
        "<div class='card'><div class='k'>Cloud Verified</div><div class='v'>"+d.ledger.cloudVerified+"</div><div class='sub'>"+d.ledger.unknownCloud+" unknown · "+d.ledger.cleaned+" cleaned</div></div>"+
      "</div>"+
      "<div class='card'><div class='row between'><b>Live Graphs</b><div class='row'>"+timeChips()+"</div></div>"+
        "<div class='grid2' style='margin-top:10px'>"+
          "<div><div class='k'>Transfer Speed ("+esc(d.transfer.mbps)+")</div>"+svgLine(state.metrics,"bps","var(--acc)")+"</div>"+
          "<div><div class='k'>Temperature (°C)</div>"+svgLine(state.metrics,"temp","var(--warn)",60)+"</div>"+
        "</div>"+
      "</div>"+
      "<div class='card'><b>HomeDroid Service Controls</b><div class='grid' style='margin-top:10px'>"+
        svcCard("Hub Server",d.enabled?"Running":"Stopped","hub",isAdm?["restart","stop","start"]:[])+
        svcCard("Auto Sync",d.autoSyncEnabled?"Active":"Paused","sync",isAdm?["pause","resume"]:[])+
        svcCard("Device Discovery","Running","discovery",isAdm?["rescan"]:[])+
        svcCard("Media Indexer","Running","scanner",isAdm?["reindex"]:[])+
        svcCard("Cloud Verification",d.cloudCapability,"cloud",[])+
        svcCard("Smart Cleanup",d.cleanupSchedule,"cleanup",isAdm?["run"]:[])+
        svcCard("Database Manager","Healthy","database",isAdm?["backup"]:[])+
      "</div></div>";
  } else if(state.tab==="transfers"){
    const t=d.transfer;
    const pct=t.active&&t.total>0?Math.round(100*t.bytes/t.total):0;
    el.innerHTML=
      "<div class='card'><div class='row between'><b>Live Transfer</b><span>"+(t.active?fmt(t.bps)+"/s · "+esc(t.mbps):"Idle")+"</span></div>"+
      "<div class='sub'>"+(t.active?esc(t.file)+" ("+fmt(t.bytes)+" / "+fmt(t.total)+")":"Waiting for incoming media")+"</div>"+
      "<div class='bar'><i style='width:"+pct+"%'></i></div></div>"+
      "<div class='card'><b>Live Backup Pipeline</b><div class='pipe' style='margin-top:10px'>"+
        stage("ok","Detected")+"→"+stage("ok","SHA-256")+"→"+stage("skip","Dedup")+"→"+
        stage(t.active?"info":"ok","Wi-Fi Transfer")+"→"+stage("ok","Verified")+"→"+
        stage("ok","Indexed")+"→"+stage("warn","Cloud ("+d.ledger.unknownCloud+")")+"→"+
        stage("ok","Ledger ("+d.ledger.unique+")")+"→"+stage("ok","Cleaned ("+d.ledger.cleaned+")")+
      "</div></div>"+
      "<div class='card'><b>Recent Activity</b><table><thead><tr><th>Time</th><th>Event</th><th>Detail</th></tr></thead><tbody>"+
      d.history.map(h=>"<tr><td>"+esc(fmtTime(h.ts))+"</td><td><span class='dot "+(h.ok?"ok":"err")+"'></span>"+esc(h.title)+"</td><td>"+esc(h.detail)+"</td></tr>").join("")+
      "</tbody></table></div>";
  } else if(state.tab==="cloud"){
    el.innerHTML=
      "<div class='banner'><b>"+esc(d.cloudCapability)+"</b> — "+esc(d.cloudLimitation)+"</div>"+
      "<div class='grid'>"+
        "<div class='card'><div class='k'>Cloud Verified</div><div class='v'>"+d.ledger.cloudVerified+"</div></div>"+
        "<div class='card'><div class='k'>Pending Verification</div><div class='v'>"+d.ledger.pendingCloud+"</div></div>"+
        "<div class='card'><div class='k'>Unknown Status</div><div class='v'>"+d.ledger.unknownCloud+"</div></div>"+
        "<div class='card'><div class='k'>Protected Files</div><div class='v'>"+d.ledger.protected+"</div></div>"+
      "</div>"+
      "<div class='card'><div class='row between'><b>Cloud Verification Center</b>"+(isAdm?"<button class='primary' onclick=\"confirmCloud('ALL')\">Confirm All Verified in Google Photos</button>":"")+"</div>"+
      "<div class='sub' style='margin-top:4px'>Only confirm items after checking they are backed up inside Google Photos. Confirmed items become eligible for safe cleanup.</div>"+
      "<div id='cloudList' style='overflow-x:auto;margin-top:10px'><div class='sub'>Loading records…</div></div></div>";
    loadCloudCenter();
  } else if(state.tab==="cleanup"){
    el.innerHTML=
      "<div class='card'><div class='row between'><b>Smart Cleanup Scheduler</b>"+(isAdm?"<button class='primary' onclick='runCleanup()'>Run Safe Cleanup Now</button>":"")+"</div>"+
      "<div class='sub'>Schedule: "+esc(d.cleanupSchedule)+" · Last cleanup: "+esc(fmtTime(d.lastCleanupAt))+" · Eligible: "+d.ledger.eligible+"</div></div>"+
      "<div class='card'><b>Cleanup History</b><table><thead><tr><th>Time</th><th>Deleted</th><th>Skipped</th><th>Reclaimed</th><th>Reason</th></tr></thead><tbody>"+
      d.cleanupHistory.map(c=>"<tr><td>"+esc(fmtTime(c.ts))+"</td><td>"+c.deleted+"</td><td>"+c.skipped+"</td><td>"+fmt(c.reclaimed)+"</td><td>"+esc(c.reason)+"</td></tr>").join("")+
      "</tbody></table></div>";
  } else if(state.tab==="battery"){
    el.innerHTML=
      "<div class='grid'>"+
        "<div class='card'><div class='k'>Battery</div><div class='v'>"+(d.batteryPercent>=0?d.batteryPercent+"%":"—")+(d.charging?" ⚡":"")+"</div></div>"+
        "<div class='card'><div class='k'>Temperature</div><div class='v'>"+d.temperatureC.toFixed(1)+"°C</div><div class='sub'>"+esc(d.thermalStatus)+"</div></div>"+
        "<div class='card'><div class='k'>Voltage</div><div class='v'>"+(d.batteryVoltageMv>0?(d.batteryVoltageMv/1000).toFixed(2)+" V":"—")+"</div></div>"+
      "</div>"+
      "<div class='card'><div class='row between'><b>Temperature History</b><div class='row'>"+timeChips()+"</div></div>"+svgLine(state.metrics,"temp","var(--warn)",60)+"</div>";
  } else if(state.tab==="analytics"||state.tab==="network"){
    el.innerHTML=
      "<div class='card'><div class='row between'><b>"+(state.tab==="network"?"LAN Traffic":"Performance Analytics")+"</b><div class='row'>"+timeChips()+"</div></div>"+
        "<div class='grid2' style='margin-top:10px'>"+
          "<div><div class='k'>Transfer Speed (B/s)</div>"+svgLine(state.metrics,"bps","var(--acc)")+"</div>"+
          "<div><div class='k'>Storage Used (%)</div>"+svgLine(state.metrics,"stor","var(--info)",100)+"</div>"+
          "<div><div class='k'>CPU (%)</div>"+svgLine(state.metrics,"cpu","var(--skip)",100)+"</div>"+
          "<div><div class='k'>RAM (%)</div>"+svgLine(state.metrics,"ram","var(--ok)",100)+"</div>"+
        "</div>"+
      "</div>"+
      "<div class='card'><b>Network Interfaces</b><div class='sub'>LAN IPs: "+esc(d.localIps.join(", ")||"None")+" · Connected Senders: "+esc(d.connectedSenders.join(", ")||"None")+"</div></div>";
  } else if(state.tab==="automation"){
    el.innerHTML=
      "<div class='card'><b>Background Tasks & Schedule</b><div class='sub'>Cleanup schedule: "+esc(d.cleanupSchedule)+" · Auto sync: "+(d.autoSyncEnabled?"ON":"OFF")+"</div>"+
      (isAdm?"<div class='row' style='margin-top:10px'><select id='schedSel'><option>EVERY_1H</option><option>EVERY_3H</option><option selected>EVERY_5H</option><option>EVERY_6H</option><option>EVERY_12H</option><option>NIGHTLY</option><option>MANUAL</option><option>DISABLED</option></select><button class='primary' onclick='saveSched()'>Save</button></div>":"")+
      "</div>";
  } else if(state.tab==="settings"){
    el.innerHTML=
      "<div class='card'><b>Dashboard Preferences</b><div class='row' style='margin-top:10px'>"+
      "<button onclick=\"setTheme('dark')\">Dark</button><button onclick=\"setTheme('amoled')\">AMOLED</button><button onclick=\"setTheme('light')\">Light</button>"+
      "<button onclick=\"setLang('en')\">English</button><button onclick=\"setLang('te')\">తెలుగు</button><button onclick='toggleKiosk()'>Kiosk Mode</button></div></div>"+
      (isAdm?"<div class='card'><b>Storage Reserve (GB)</b><div class='row' style='margin-top:10px'><input id='resGb' type='number' min='1' max='500' value='5'><button class='primary' onclick='saveReserve()'>Save</button></div></div>":"");
  }
}
function svcCard(title,status,svcName,actions){
  return"<div class='card' style='padding:12px'><div class='k'>"+esc(title)+"</div><div style='margin:6px 0;font-weight:600'>"+esc(status)+"</div><div class='row'>"+
    actions.map(a=>"<button onclick=\"svc('"+svcName+"','"+a+"')\">"+a+"</button>").join("")+"</div></div>";
}
function stage(cls,txt){return"<span class='stage'><span class='dot "+cls+"'></span>"+esc(txt)+"</span>";}
async function runCleanup(){const r=await fetch("/api/cleanup/run",{method:"POST"});const d=await r.json();alert("Deleted: "+d.deleted+" | Skipped: "+d.skipped+" | Reclaimed: "+fmt(d.bytesReclaimed)+(d.blockedReason?"\n\n"+d.blockedReason:""));}
async function saveSched(){await fetch("/api/settings",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({cleanupSchedule:document.getElementById("schedSel").value})});alert("Saved");}
async function saveReserve(){await fetch("/api/settings",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({reserveGb:document.getElementById("resGb").value})});alert("Saved");}
async function loadDevices(){
  const r=await fetch("/api/devices");if(!r.ok)return;const d=await r.json();
  document.getElementById("pageContent").innerHTML="<div class='grid'>"+(d.devices.length?d.devices.map(x=>"<div class='card'><div class='row between'><b>📱 "+esc(x.name)+"</b><span class='dot "+(x.online?"ok":"warn")+"'></span></div><div class='sub'>"+(x.online?"Connected now":"Paired offline")+"</div>"+(state.role==="ADMIN"?"<div style='margin-top:8px'><button class='danger' onclick=\"revokePeer('"+esc(x.key)+"')\">Remove Pairing</button></div>":"")+"</div>").join(""):"<div class='card'>No paired devices yet.</div>")+"</div>";
}
async function revokePeer(k){if(!confirm("Remove pairing?"))return;await fetch("/api/devices/revoke",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({key:k})});loadDevices();}
async function loadLedger(){
  const el=document.getElementById("pageContent");
  el.innerHTML="<div class='card'><div class='row between'><div class='row'><input id='lq' placeholder='Search name or SHA-256' oninput='queryLedger()'><select id='ls' onchange='queryLedger()'><option value=''>All states</option><option>CLOUD_VERIFIED</option><option>CLOUD_STATUS_UNKNOWN</option><option>LOCAL_COPY_DELETED</option><option>PROTECTED</option><option>TRANSFER_FAILED</option></select></div><a href='/api/ledger.csv' target='_blank'><button class='primary'>Export CSV</button></a></div><div style='overflow-x:auto;margin-top:10px'><table><thead><tr><th>File</th><th>Size</th><th>State</th><th>Cloud</th><th>Cleanup</th><th>Device</th></tr></thead><tbody id='ltb'></tbody></table></div></div>";
  queryLedger();
}
async function queryLedger(){
  const q=document.getElementById("lq")?.value||"",s=document.getElementById("ls")?.value||"";
  const r=await fetch("/api/ledger?q="+encodeURIComponent(q)+"&state="+encodeURIComponent(s));if(!r.ok)return;const d=await r.json();
  document.getElementById("ltb").innerHTML=d.records.map(x=>"<tr><td>"+esc(x.name)+"</td><td>"+fmt(x.size)+"</td><td>"+esc(x.state)+"</td><td>"+esc(x.cloudStatus)+"</td><td>"+esc(x.cleanupStatus)+"</td><td>"+esc(x.device||"—")+"</td></tr>").join("");
}
async function loadGallery(){
  const el=document.getElementById("pageContent");
  el.innerHTML="<div class='card'><div class='row between'><b>Local Staging Gallery</b><input id='gq' placeholder='Search media' oninput='queryGallery()'></div><div id='ggrid' class='gallery' style='margin-top:12px'></div></div>";
  queryGallery();
}
async function queryGallery(){
  const q=document.getElementById("gq")?.value||"";
  const r=await fetch("/api/gallery?q="+encodeURIComponent(q));if(!r.ok)return;const d=await r.json();
  document.getElementById("ggrid").innerHTML=d.items.map(x=>{
    const isVid=(x.mime||"").startsWith("video/");
    const thumb=x.localAvailable?(isVid?"<div style='height:120px;display:flex;align-items:center;justify-content:center;background:#09100d;font-size:32px'>🎬</div>":"<img loading='lazy' src='/api/media?path="+encodeURIComponent(x.relPath)+"'>"):"<div style='height:120px;display:flex;align-items:center;justify-content:center;background:#121715;color:var(--mut);font-size:11px;padding:8px;text-align:center'>History only (local copy cleaned)</div>";
    return"<div class='tile' onclick=\"openMedia('"+esc(x.relPath)+"','"+esc(x.mime)+"',"+x.localAvailable+")\">"+thumb+"<div class='meta'><b>"+esc(x.name)+"</b><div class='sub'>"+fmt(x.size)+" · "+esc(x.cloudStatus)+"</div></div></div>";
  }).join("")||"<div class='sub'>No media records yet.</div>";
}
function openMedia(rel,mime,avail){
  if(!avail)return;
  const url="/api/media?path="+encodeURIComponent(rel);
  document.getElementById("modalBody").innerHTML=mime.startsWith("video/")?"<video controls autoplay src='"+url+"'></video>":"<img src='"+url+"'>";
  document.getElementById("modalDl").href=url+"&download=1";
  document.getElementById("mediaModal").classList.remove("hidden");
}
async function loadFiles(dir){
  state.dir=dir||"";
  const r=await fetch("/api/files?dir="+encodeURIComponent(state.dir));if(!r.ok)return;const d=await r.json();
  const up=state.dir.includes("/")?state.dir.substring(0,state.dir.lastIndexOf("/")):"";
  document.getElementById("pageContent").innerHTML="<div class='card'><div class='row between'><b>📁 /"+esc(state.dir)+"</b>"+(state.dir?"<button onclick=\"loadFiles('"+esc(up)+"')\">⬆ Up</button>":"")+"</div><table><thead><tr><th>Name</th><th>Size</th><th>Action</th></tr></thead><tbody>"+
    d.entries.map(f=>"<tr><td>"+(f.dir?"📁 ":"📄 ")+esc(f.name)+"</td><td>"+(f.dir?"Folder":fmt(f.size))+"</td><td>"+(f.dir?"<button onclick=\"loadFiles('"+esc(f.relPath)+"')\">Open</button>":"<a href='/api/media?path="+encodeURIComponent(f.relPath)+"&download=1' target='_blank'><button>Download</button></a>")+"</td></tr>").join("")+"</tbody></table></div>";
}
async function loadLogs(){
  const r=await fetch("/api/logs");if(!r.ok)return;const d=await r.json();state.lastLogText=d.text;
  document.getElementById("pageContent").innerHTML="<div class='card'><div class='row between'><b>Live Logs Center</b><div class='row'><button onclick='loadLogs()'>Refresh</button><button onclick=\"navigator.clipboard?.writeText(state.lastLogText)\">Copy All</button><a href='/api/logs/download'><button>Download</button></a>"+(state.role==="ADMIN"?"<button class='danger' onclick='clearLogs()'>Clear</button>":"")+"</div></div><pre style='margin-top:10px'>"+esc(d.text||"No logs yet.")+"</pre></div>";
}
async function clearLogs(){await fetch("/api/logs/clear",{method:"POST"});loadLogs();}
async function loadSessions(){
  const r=await fetch("/api/sessions");if(!r.ok)return;const d=await r.json();
  const isAdm=state.role==="ADMIN";
  document.getElementById("pageContent").innerHTML=
    (isAdm?"<div class='card'><b>Change Admin Password</b><div class='row' style='margin-top:10px'><input id='newPw' type='password' placeholder='New password (min 4 chars)'><button class='primary' onclick='changePw()'>Update &amp; Logout All</button></div></div><div class='card'><b>Read-Only Viewer Password</b><div class='row' style='margin-top:10px'><input id='vPw' type='password' placeholder='Viewer password (blank to disable)'><button onclick='saveViewerPw()'>Save</button></div></div>":"")+
    "<div class='card'><div class='row between'><b>Trusted Browser Sessions (No Auto-Expiry)</b>"+(isAdm?"<button class='danger' onclick='logoutAll()'>Logout All Devices</button>":"")+"</div><table style='margin-top:10px'><thead><tr><th>Device</th><th>Role</th><th>IP</th><th>Last Seen</th><th>Action</th></tr></thead><tbody>"+
    d.sessions.map(s=>"<tr><td>"+esc(s.device)+(s.current?" (This)":"")+"</td><td>"+esc(s.role)+"</td><td>"+esc(s.ip||"—")+"</td><td>"+esc(fmtTime(s.lastSeenAt))+"</td><td>"+(isAdm?"<button class='danger' onclick=\"revokeSess('"+esc(s.id)+"')\">Remove</button>":"—")+"</td></tr>").join("")+"</tbody></table></div>";
}
async function changePw(){const pw=document.getElementById("newPw").value;const r=await fetch("/api/security/password",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({password:pw})});if(r.ok){alert("Password updated. Please sign in again.");checkAuth();}else{const d=await r.json();alert(d.error);}}
async function saveViewerPw(){const pw=document.getElementById("vPw").value;const r=await fetch("/api/security/viewer-password",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({password:pw})});if(r.ok)alert("Viewer password updated");else{const d=await r.json();alert(d.error);}}
async function revokeSess(id){await fetch("/api/sessions/revoke",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({id:id})});loadSessions();}
async function logoutAll(){if(!confirm("Logout ALL trusted devices?"))return;await fetch("/api/sessions/logout-all",{method:"POST"});checkAuth();}
checkAuth();
</script>
</body>
</html>
        """.trimIndent()
    }
}
