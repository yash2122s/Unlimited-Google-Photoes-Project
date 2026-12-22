package dev.lantern.core

import java.io.*
import java.net.*
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import kotlin.concurrent.thread

const val WEB_DASHBOARD_PORT = 8788

/**
 * Snapshot provided to the embedded Local Web Dashboard and JSON API.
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
    val cleanupHistory: List<CleanupHistoryEvent>
)

/**
 * Optional, authenticated, zero-CDN embedded local web dashboard hosted by the Hub.
 * Supports plain HTTP on loopback/LAN (token-gated) or HTTPS using the Hub's ECDSA certificate.
 */
class WebDashboardServer(
    private val port: Int = WEB_DASHBOARD_PORT,
    private val bindLocalOnly: Boolean = false,
    private val accessToken: String,
    private val snapshotProvider: () -> DashboardSnapshot,
    private val ledgerProvider: () -> LedgerStore,
    private val logsProvider: () -> DiagnosticLog,
    private val onRunCleanup: () -> CleanupReport = { CleanupReport(0, 0, 0L, "Unavailable") },
    private val sslIdentity: Identity? = null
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
                    if (!addr.isLoopbackAddress && !addr.isSiteLocalAddress && !addr.isLinkLocalAddress) {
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

    private fun isAuthorized(headers: Map<String, String>, query: Map<String, String>): Boolean {
        val headerToken = headers["x-lantern-token"].orEmpty()
        val authHeader = headers["authorization"].orEmpty()
        val bearer = if (authHeader.startsWith("Bearer ", true)) authHeader.drop(7).trim() else ""
        val cookieToken = headers["cookie"].orEmpty()
            .split(';')
            .map { it.trim() }
            .firstOrNull { it.startsWith("lantern_token=") }
            ?.removePrefix("lantern_token=")
            .orEmpty()
        val queryToken = query["token"].orEmpty()
        return constantTimeEquals(accessToken, headerToken) ||
            constantTimeEquals(accessToken, bearer) ||
            constantTimeEquals(accessToken, cookieToken) ||
            constantTimeEquals(accessToken, queryToken)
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
        val queryRaw = fullTarget.substringAfter('?', "")
        val query = if (queryRaw.isEmpty()) emptyMap() else queryRaw.split('&').mapNotNull {
            val idx = it.indexOf('=')
            if (idx <= 0) null else URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
        }.toMap()

        val headers = HashMap<String, String>()
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }

        if (path == "/" || path == "/index.html") {
            val setCookie = if (constantTimeEquals(accessToken, query["token"].orEmpty()))
                "lantern_token=$accessToken; HttpOnly; SameSite=Strict; Path=/" else null
            sendResponse(out, 200, "OK", "text/html; charset=utf-8", DASHBOARD_HTML.toByteArray(StandardCharsets.UTF_8), setCookie)
            return
        }

        if (!isAuthorized(headers, query)) {
            sendResponse(out, 401, "Unauthorized", "application/json", """{"error":"Unauthorized. Provide X-Lantern-Token or ?token=..."}""".toByteArray(StandardCharsets.UTF_8))
            return
        }

        when {
            method == "GET" && path == "/api/overview" -> {
                val json = buildOverviewJson(snapshotProvider())
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/ledger" -> {
                val q = query["q"].orEmpty().lowercase()
                val stateFilter = query["state"].orEmpty().uppercase()
                val limit = (query["limit"]?.toIntOrNull() ?: 200).coerceIn(1, 1000)
                val records = ledgerProvider().allRecords().filter { r ->
                    (q.isEmpty() || r.originalFilename.lowercase().contains(q) || r.sha256.startsWith(q) || r.sourceDeviceId.lowercase().contains(q)) &&
                        (stateFilter.isEmpty() || r.state.name == stateFilter)
                }.take(limit)
                val items = records.joinToString(",") { r ->
                    """{"id":${jsonEsc(r.id)},"sha256":${jsonEsc(r.sha256)},"name":${jsonEsc(r.originalFilename)},"size":${r.sizeBytes},"device":${jsonEsc(r.sourceDeviceId)},"state":${jsonEsc(r.state.name)},"cloudStatus":${jsonEsc(r.cloudStatus.name)},"cleanupStatus":${jsonEsc(r.cleanupStatus.name)},"dest":${jsonEsc(r.cloudDestinationId)},"protected":${r.isProtected},"error":${jsonEsc(r.lastError)}}"""
                }
                sendResponse(out, 200, "OK", "application/json", """{"records":[$items]}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/ledger.csv" -> {
                val csv = ledgerProvider().exportCsv()
                sendResponse(out, 200, "OK", "text/csv; charset=utf-8", csv.toByteArray(StandardCharsets.UTF_8), extraHeaders = mapOf("Content-Disposition" to "attachment; filename=\"lantern-ledger.csv\""))
            }
            method == "GET" && path == "/api/logs" -> {
                val logs = logsProvider().snapshot(250).joinToString(",") { e ->
                    """{"ts":${e.timestamp},"level":${jsonEsc(e.level)},"tag":${jsonEsc(e.tag)},"msg":${jsonEsc(e.message)}}"""
                }
                val text = logsProvider().exportText()
                sendResponse(out, 200, "OK", "application/json", """{"entries":[$logs],"text":${jsonEsc(text)}}""".toByteArray(StandardCharsets.UTF_8))
            }
            method == "POST" && path == "/api/cleanup/run" -> {
                val report = onRunCleanup()
                val json = """{"deleted":${report.deleted},"skipped":${report.skipped},"bytesReclaimed":${report.bytesReclaimed},"blockedReason":${jsonEsc(report.blockedReason)}}"""
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/health" -> {
                val s = snapshotProvider()
                val json = """{"ok":true,"version":${jsonEsc(s.version)},"mode":${jsonEsc(s.mode)},"uptime":${jsonEsc(s.uptime)},"ledgerRecovered":${ledgerProvider().recoveredFromBackup}}"""
                sendResponse(out, 200, "OK", "application/json", json.toByteArray(StandardCharsets.UTF_8))
            }
            method == "GET" && path == "/api/events" -> {
                // Server-Sent Events stream for real-time dashboard updates without polling overhead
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

    private fun buildOverviewJson(s: DashboardSnapshot): String {
        val t = s.activeTransfer
        val l = s.ledgerStats
        val st = s.storage
        val ips = s.localIps.joinToString(",") { jsonEsc(it) }
        val devs = s.pairedDevices.joinToString(",") { jsonEsc(it) }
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
            "uptime":${jsonEsc(s.uptime)},
            "localIps":[$ips],
            "pairedDevices":[$devs],
            "batteryPercent":${s.batteryPercent},
            "charging":${s.charging},
            "temperatureC":${s.temperatureC},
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
        // Self-contained, responsive HTML5/CSS3/JS dashboard with zero external CDN dependencies
        private val DASHBOARD_HTML = """
<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Lantern v2.0 — Local Hub Dashboard</title>
<style>
:root{--bg:#f4f7f3;--card:#fff;--fg:#17221c;--mut:#5b6b62;--acc:#086650;--bdr:#dbe4dd;--err:#b42318;--warn:#b54708}
@media(prefers-color-scheme:dark){:root{--bg:#0e1511;--card:#16201a;--fg:#e8f0eb;--mut:#92a69b;--acc:#2ca58d;--bdr:#24332a}}
*{box-sizing:border-box}body{margin:0;font-family:system-ui,-apple-system,Segoe UI,Roboto,sans-serif;background:var(--bg);color:var(--fg)}
header{padding:16px 20px;border-bottom:1px solid var(--bdr);display:flex;justify-content:space-between;align-items:center;flex-wrap:wrap;gap:8px;background:var(--card)}
h1{margin:0;font-size:20px}main{max-width:1200px;margin:0 auto;padding:16px;display:grid;gap:14px}
.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(220px,1fr));gap:12px}
.card{background:var(--card);border:1px solid var(--bdr);border-radius:12px;padding:14px}
.k{font-size:12px;color:var(--mut);text-transform:uppercase;letter-spacing:.04em}.v{font-size:22px;font-weight:700;margin-top:4px}
.bar{height:8px;background:var(--bdr);border-radius:99px;overflow:hidden;margin-top:8px}.bar>i{display:block;height:100%;background:var(--acc)}
button,input,select{font:inherit;padding:8px 12px;border-radius:8px;border:1px solid var(--bdr);background:var(--card);color:var(--fg)}
button.primary{background:var(--acc);color:#fff;border-color:var(--acc);cursor:pointer}
.row{display:flex;gap:8px;align-items:center;flex-wrap:wrap}.mut{color:var(--mut);font-size:13px}
table{width:100%;border-collapse:collapse;font-size:13px}th,td{padding:8px;border-bottom:1px solid var(--bdr);text-align:left}
pre{background:#0b110d;color:#cfe7d9;padding:12px;border-radius:8px;max-height:240px;overflow:auto;font-size:12px;margin:0}
.pill{padding:2px 8px;border-radius:99px;font-size:11px;border:1px solid var(--bdr)}
.banner{background:rgba(181,71,8,.1);border:1px solid rgba(181,71,8,.3);padding:10px 12px;border-radius:10px;font-size:13px}
</style>
</head>
<body>
<header>
  <div><h1>Lantern v2.0</h1><div class="mut" id="subtitle">Autonomous Local Photo &amp; Video Hub</div></div>
  <div class="row">
    <input id="tok" placeholder="Dashboard token" type="password" size="18">
    <button class="primary" onclick="connect()">Unlock</button>
    <button onclick="runCleanup()">Run Cleanup</button>
    <button onclick="exportCsv()">Export CSV</button>
  </div>
</header>
<main>
  <div class="banner" id="cloudBanner">Cloud verification status loading…</div>
  <div class="grid">
    <div class="card"><div class="k">Hub Status</div><div class="v" id="status">—</div><div class="mut" id="meta">—</div></div>
    <div class="card"><div class="k">Unique Backups</div><div class="v" id="unique">0</div><div class="mut" id="skipped">0 duplicates skipped</div></div>
    <div class="card"><div class="k">Cloud Verified</div><div class="v" id="cver">0</div><div class="mut" id="cunk">0 unknown · 0 pending</div></div>
    <div class="card"><div class="k">Storage Available</div><div class="v" id="avail">—</div><div class="bar"><i id="sbar" style="width:0%"></i></div><div class="mut" id="smeta">—</div></div>
  </div>
  <div class="card">
    <div class="row" style="justify-content:space-between"><b>Live Transfer</b><span class="mut" id="speed">—</span></div>
    <div class="mut" id="tfile" style="margin-top:6px">Idle</div>
    <div class="bar"><i id="tbar" style="width:0%"></i></div>
    <svg id="graph" viewBox="0 0 600 80" style="width:100%;height:70px;margin-top:8px"><polyline id="gline" fill="none" stroke="var(--acc)" stroke-width="2" points=""/></svg>
  </div>
  <div class="card">
    <div class="row" style="justify-content:space-between;margin-bottom:8px"><b>Permanent Backup Ledger</b>
      <div class="row"><input id="q" placeholder="Search name or SHA-256" oninput="loadLedger()"><select id="sf" onchange="loadLedger()"><option value="">All states</option><option>CLOUD_VERIFIED</option><option>CLOUD_STATUS_UNKNOWN</option><option>LOCAL_COPY_DELETED</option><option>PROTECTED</option><option>TRANSFER_FAILED</option></select></div>
    </div>
    <div style="overflow-x:auto"><table><thead><tr><th>File</th><th>Size</th><th>State</th><th>Cloud</th><th>Cleanup</th><th>Device</th></tr></thead><tbody id="ledger"></tbody></table></div>
  </div>
  <div class="card">
    <div class="row" style="justify-content:space-between;margin-bottom:8px"><b>Diagnostic Logs</b><div class="row"><button onclick="loadLogs()">Refresh</button><button onclick="copyLogs()">Copy All</button></div></div>
    <pre id="logs">Locked — enter token to view live logs.</pre>
  </div>
</main>
<script>
const fmt=b=>{if(!b)return"0 B";const u=["B","KB","MB","GB","TB"];let i=0;while(b>=1024&&i<u.length-1){b/=1024;i++}return b.toFixed(i>1?2:1)+" "+u[i]};
let token=new URLSearchParams(location.search).get("token")||localStorage.getItem("lantern_tok")||"";
if(token)document.getElementById("tok").value=token;
let pts=[],es=null,lastLogText="";
function hdr(){return token?{"X-Lantern-Token":token}:{}}
function connect(){
  token=document.getElementById("tok").value.trim();
  if(token)localStorage.setItem("lantern_tok",token);
  if(es)es.close();
  loadAll();
  es=new EventSource("/api/events?token="+encodeURIComponent(token));
  es.onmessage=e=>render(JSON.parse(e.data));
}
function render(d){
  document.getElementById("subtitle").textContent=d.deviceName+" · "+d.mode+" · v"+d.version+" · uptime "+d.uptime;
  document.getElementById("status").textContent=d.status;
  document.getElementById("meta").textContent=(d.localIps.join(", ")||"no LAN IP")+" · Battery "+d.batteryPercent+"%"+(d.charging?" ⚡":"")+" · "+d.pairedDevices.length+" device(s)";
  document.getElementById("unique").textContent=d.ledger.unique;
  document.getElementById("skipped").textContent=d.ledger.skipped+" duplicates skipped · "+fmt(d.ledger.receivedBytes);
  document.getElementById("cver").textContent=d.ledger.cloudVerified;
  document.getElementById("cunk").textContent=d.ledger.unknownCloud+" unknown · "+d.ledger.pendingCloud+" pending · "+d.ledger.cleaned+" cleaned";
  document.getElementById("avail").textContent=fmt(d.storage.available);
  const usedPct=d.storage.total>0?Math.min(100,Math.round(100*d.storage.used/d.storage.total)):0;
  document.getElementById("sbar").style.width=usedPct+"%";
  document.getElementById("smeta").textContent="Total "+fmt(d.storage.total)+" · Reserve "+fmt(d.storage.reserved)+" · "+d.storage.pressure;
  document.getElementById("cloudBanner").textContent="Cloud Verification ["+d.cloudCapability+"]: "+d.cloudLimitation;
  const t=d.transfer;
  document.getElementById("tfile").textContent=t.active?(t.file+" ("+fmt(t.bytes)+" / "+fmt(t.total)+")"):"Idle — waiting for changes";
  document.getElementById("tbar").style.width=(t.active&&t.total>0?Math.min(100,Math.round(100*t.bytes/t.total)):0)+"%";
  document.getElementById("speed").textContent=t.active?(fmt(t.bps)+"/s · "+t.mbps):"—";
  pts.push(t.active?t.bps:0);if(pts.length>40)pts.shift();
  const max=Math.max(1024,...pts);
  document.getElementById("gline").setAttribute("points",pts.map((v,i)=>(i*(600/39))+","+(75-(v/max)*65)).join(" "));
}
async function loadAll(){
  const r=await fetch("/api/overview",{headers:hdr()});
  if(r.ok)render(await r.json());
  loadLedger();loadLogs();
}
async function loadLedger(){
  const q=document.getElementById("q").value,sf=document.getElementById("sf").value;
  const r=await fetch("/api/ledger?q="+encodeURIComponent(q)+"&state="+encodeURIComponent(sf),{headers:hdr()});
  if(!r.ok)return;
  const d=await r.json();
  document.getElementById("ledger").innerHTML=d.records.map(x=>"<tr><td>"+x.name+"</td><td>"+fmt(x.size)+"</td><td><span class=\"pill\">"+x.state+"</span></td><td>"+x.cloudStatus+"</td><td>"+x.cleanupStatus+"</td><td>"+(x.device||"—")+"</td></tr>").join("");
}
async function loadLogs(){
  const r=await fetch("/api/logs",{headers:hdr()});
  if(!r.ok)return;
  const d=await r.json();lastLogText=d.text;
  document.getElementById("logs").textContent=d.text||"No logs yet.";
}
async function runCleanup(){
  const r=await fetch("/api/cleanup/run",{method:"POST",headers:hdr()});
  if(r.ok){const d=await r.json();alert("Deleted: "+d.deleted+" | Skipped: "+d.skipped+" | Reclaimed: "+fmt(d.bytesReclaimed)+(d.blockedReason?"\n\n"+d.blockedReason:""));loadAll();}
}
function exportCsv(){window.open("/api/ledger.csv?token="+encodeURIComponent(token),"_blank");}
function copyLogs(){navigator.clipboard?.writeText(lastLogText||"");}
if(token)connect();
</script>
</body>
</html>
        """.trimIndent()
    }
}
