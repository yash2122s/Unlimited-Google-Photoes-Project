package dev.lantern.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.Channels
import java.nio.file.*
import java.nio.file.attribute.BasicFileAttributes
import kotlin.random.Random

class LanternV2Test {
    @get:Rule val temp = TemporaryFolder()

    private class LocalTree(override val key: String) : Tree {
        private val base = Paths.get(key).toAbsolutePath().normalize()
        private fun path(id: String): Path = Paths.get(id).toAbsolutePath().normalize().also { require(it.startsWith(base)) }
        private fun node(p: Path): Node {
            val a = Files.readAttributes(p, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            return Node(p.toString(), p.fileName?.toString() ?: p.toString(), a.size(), a.lastModifiedTime().toMillis(), a.isDirectory)
        }
        override fun root(): Node = if (Files.isDirectory(base)) node(base) else error("Waiting for selected folder.")
        override fun children(dir: Node): List<Node> = Files.newDirectoryStream(path(dir.id)).use { s -> s.map(::node) }
        override fun open(n: Node): InputStream = Files.newInputStream(path(n.id), LinkOption.NOFOLLOW_LINKS)
        override fun create(parent: Node, name: String, directory: Boolean): Node {
            val target = path(parent.id).resolve(name)
            return node(if (directory) Files.createDirectory(target) else Files.createFile(target))
        }
        override fun append(n: Node, offset: Long): OutputStream {
            val ch = Files.newByteChannel(path(n.id), setOf(StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS))
            check(ch.size() == offset)
            ch.position(offset)
            return Channels.newOutputStream(ch)
        }
        override fun rename(n: Node, name: String): Node {
            val p = path(n.id)
            return node(Files.move(p, p.resolveSibling(name)))
        }
        override fun remove(n: Node) { Files.delete(path(n.id)) }
    }

    private fun local(ticket: String) = ticket.substringBeforeLast('|') + "|127.0.0.1"
    private fun writeFile(root: File, rel: String, bytes: ByteArray) = File(root, rel).also { it.parentFile.mkdirs(); it.writeBytes(bytes) }
    private fun batch(t: Tree) = t.walk().filter { it.node.media() }.map { Outgoing(it, Content(it.node.size, digest(t.open(it.node)))) }

    @Test fun testStateMachineValidAndInvalidTransitions() {
        assertTrue(BackupState.canTransition(BackupState.DISCOVERED, BackupState.HASHING))
        assertTrue(BackupState.canTransition(BackupState.CLOUD_VERIFIED, BackupState.CLEANUP_ELIGIBLE))
        assertTrue(BackupState.canTransition(BackupState.CLEANUP_ELIGIBLE, BackupState.LOCAL_COPY_DELETED))
        assertFalse(BackupState.canTransition(BackupState.DISCOVERED, BackupState.LOCAL_COPY_DELETED))
        assertFalse(BackupState.canTransition(BackupState.TRANSFERRING, BackupState.CLEANUP_ELIGIBLE))
    }

    @Test fun testLedgerPersistsAndSkipsDeletedVerifiedFiles() {
        val srcDir = temp.newFolder("src")
        val dstDir = temp.newFolder("dst")
        val stateDir = temp.newFolder("state")
        val source = LocalTree(srcDir.path)
        val dest = Destination.select(LocalTree(dstDir.path))
        val id = Identity(Book(File(stateDir, "settings")), "Hub")
        val ledger = LedgerStore(File(stateDir, "ledger"))
        val destId = "google-photos-default"

        val bytes = Random(1).nextBytes(4096)
        writeFile(srcDir, "DCIM/photo1.jpg", bytes)
        val sha = digest(bytes.inputStream())

        var hub = Hub(id, dest, Book(File(stateDir, "cache")), Book(File(stateDir, "parts")), ledger = ledger, cloudDestinationId = { destId }) {}
        try {
            val link = pair(local(id.invite()), "Sender").copy(host = "127.0.0.1")
            // Day 1: initial upload
            val s1 = sync(source, batch(source), link)
            assertEquals(1, s1.uploaded)
            assertEquals(bytes.size.toLong(), s1.bytes)

            // Confirm cloud verification and simulate staging deletion
            ledger.markCloudVerified(destId, sha, "test-verified")
            dstDir.walk().filter { it.isFile && it.name.endsWith(".jpg") }.forEach { it.delete() }
            ledger.markLocalCopyDeleted(destId, sha)
            hub.close()

            // Restart Hub with reloaded ledger (simulates reboot & cleared staging folder)
            val reloaded = LedgerStore(File(stateDir, "ledger"))
            hub = Hub(id, dest, Book(File(stateDir, "cache")), Book(File(stateDir, "parts")), ledger = reloaded, cloudDestinationId = { destId }) {}

            // Day 2: sender still has original photo -> MUST upload 0 bytes
            val s2 = sync(source, batch(source), link)
            assertEquals(0, s2.uploaded)
            assertEquals(0L, s2.bytes)
            assertEquals(1, s2.present)

            // Rename original photo -> still 0 bytes uploaded
            File(srcDir, "DCIM/photo1.jpg").renameTo(File(srcDir, "DCIM/renamed_photo.jpg"))
            val s3 = sync(source, batch(source), link)
            assertEquals(0, s3.uploaded)
            assertEquals(0L, s3.bytes)
            assertEquals(1, s3.present)

            // Add 1 new photo -> exactly 1 transferred
            writeFile(srcDir, "DCIM/new_photo.jpg", Random(2).nextBytes(2048))
            val s4 = sync(source, batch(source), link)
            assertEquals(1, s4.uploaded)
            assertEquals(1, s4.present)
        } finally {
            hub.close()
        }
    }

    @Test fun testCloudVerificationHonestAndBlocksAutomaticCleanup() {
        val staging = temp.newFolder("staging")
        val stateDir = temp.newFolder("state")
        val f = writeFile(staging, "photo.jpg", Random(42).nextBytes(1024))
        val sha = digest(f.inputStream())

        val settings = Book(File(stateDir, "settings"))
        val journal = Book(File(stateDir, "journal"))
        val ledger = LedgerStore(File(stateDir, "ledger"))
        val cloud = CloudVerificationManager(settings, ledger) // Default: GooglePhotosAppVerifier

        assertFalse(cloud.automaticCleanupPermitted)
        assertEquals(CloudCapability.USER_ASSISTED, cloud.capability)

        ledger.markTransferCompleted(
            destinationId = cloud.destinationId,
            sha256 = sha,
            filename = "photo.jpg",
            sizeBytes = f.length(),
            sourceDeviceId = "Xiaomi12Pro",
            sourceFolder = "DCIM",
            sourceFileId = "1",
            stagingPath = f.absolutePath
        )

        val cleanup = CleanupEngine(settings, journal, ledger, cloud)
        val report = cleanup.runCleanup(staging, forceManual = true)
        assertEquals(0, report.deleted)
        assertEquals(1, report.skipped)
        assertTrue("Unverified staging file must NEVER be deleted", f.exists())
    }

    @Test fun testCleanupBlocksModifiedFileAndOutsideDirectory() {
        val staging = temp.newFolder("staging")
        val outside = temp.newFolder("outside")
        val f = writeFile(staging, "safe.jpg", "original-bytes".toByteArray())
        val sha = digest(f.inputStream())
        val outsideFile = writeFile(outside, "personal.jpg", "original-bytes".toByteArray())

        val rec = BackupRecord(
            sha256 = sha,
            originalFilename = "safe.jpg",
            sizeBytes = f.length(),
            transferCompletedAt = System.currentTimeMillis(),
            integrityStatus = IntegrityStatus.VERIFIED,
            cloudStatus = CloudBackupStatus.VERIFIED,
            cloudVerificationMethod = "test-api",
            cloudVerifiedAt = System.currentTimeMillis(),
            cloudDestinationId = "dest-a",
            state = BackupState.CLEANUP_ELIGIBLE,
            localStagingPath = f.absolutePath
        )

        // Outside directory must be preserved
        val dOut = CleanupEligibilityEvaluator.evaluate(rec, "dest-a", staging, outsideFile, emptySet(), true, true)
        assertTrue(dOut is CleanupDecision.Preserve)

        // Wrong cloud destination must be preserved
        val dDest = CleanupEligibilityEvaluator.evaluate(rec, "dest-b", staging, f, emptySet(), true, true)
        assertTrue(dDest is CleanupDecision.Preserve)

        // Active transfer must be preserved
        val dActive = CleanupEligibilityEvaluator.evaluate(rec, "dest-a", staging, f, setOf(f.absolutePath), true, true)
        assertTrue(dActive is CleanupDecision.Preserve)

        // User-protected must be preserved
        val dProt = CleanupEligibilityEvaluator.evaluate(rec.copy(isProtected = true), "dest-a", staging, f, emptySet(), true, true)
        assertTrue(dProt is CleanupDecision.Preserve)

        // Modified content (same size!) after cloud verification must be preserved
        f.writeBytes("modified-bytes".toByteArray())
        assertEquals(rec.sizeBytes, f.length())
        val dMod = CleanupEligibilityEvaluator.evaluate(rec, "dest-a", staging, f, emptySet(), true, true)
        assertTrue(dMod is CleanupDecision.Preserve)

        // Restoring original content allows deletion
        f.writeBytes("original-bytes".toByteArray())
        val dOk = CleanupEligibilityEvaluator.evaluate(rec, "dest-a", staging, f, emptySet(), true, true)
        assertEquals(CleanupDecision.Delete, dOk)
    }

    @Test fun testCleanupCrashJournalReconciliation() {
        val staging = temp.newFolder("staging")
        val stateDir = temp.newFolder("state")
        val f = writeFile(staging, "gone.jpg", "abc".toByteArray())
        val sha = digest(f.inputStream())

        val settings = Book(File(stateDir, "settings"))
        val journal = Book(File(stateDir, "journal"))
        val ledger = LedgerStore(File(stateDir, "ledger"))
        val cloud = CloudVerificationManager(settings, ledger)

        ledger.markTransferCompleted(cloud.destinationId, sha, "gone.jpg", 3L, "dev", "", "id1", f.absolutePath)
        ledger.markCloudVerified(cloud.destinationId, sha, "test-api")

        // Simulate crash right after file deletion but before ledger commit
        f.delete()
        journal.put("cleanup.pending.$sha" to "$sha|${f.absolutePath}")

        val cleanup = CleanupEngine(settings, journal, ledger, cloud)
        cleanup.reconcileInterruptedCleanup(staging)

        assertEquals("", journal["cleanup.pending.$sha"])
        assertEquals(CleanupStatus.DELETED, ledger.get(cloud.destinationId, sha)?.cleanupStatus)
    }

    @Test fun testStorageFullPausesTransferWithoutDataLoss() {
        val srcDir = temp.newFolder("src")
        val dstDir = temp.newFolder("dst")
        val stateDir = temp.newFolder("state")
        val source = LocalTree(srcDir.path)
        val dest = Destination.select(LocalTree(dstDir.path))
        val id = Identity(Book(File(stateDir, "settings")), "Hub")
        writeFile(srcDir, "big.mp4", Random(5).nextBytes(4096))

        val hub = Hub(id, dest, Book(File(stateDir, "cache")), Book(File(stateDir, "parts")), storageCheck = { false }) {}
        try {
            val link = pair(local(id.invite()), "Sender").copy(host = "127.0.0.1")
            val res = runCatching { sync(source, batch(source), link) }
            assertTrue(res.isFailure)
            assertTrue(res.exceptionOrNull()?.message?.contains("STORAGE_FULL") == true)
            assertTrue(File(srcDir, "big.mp4").exists())
            assertTrue(dstDir.walk().none { it.isFile && it.name.endsWith(".mp4") })
        } finally {
            hub.close()
        }
    }

    @Test fun testEncryptedLedgerBackupRestoreAndLegacyMigration() {
        val dir1 = temp.newFolder("l1")
        val dir2 = temp.newFolder("l2")
        val backup = File(temp.newFolder("bk"), "ledger.enc")

        val ledger1 = LedgerStore(dir1)
        val legacyReceipts = Book(File(dir1, "receipts.properties"))
        val sha = hash("legacy-file-content")
        legacyReceipts.put("k1" to "marker-$sha")
        assertEquals(1, ledger1.migrateFromLegacy(legacyReceipts, "google-photos-default"))
        assertNotNull(ledger1.get("google-photos-default", sha))

        ledger1.exportEncrypted(backup, "StrongPass!2026")
        val ledger2 = LedgerStore(dir2)
        val imported = ledger2.importEncrypted(backup, "StrongPass!2026")
        assertEquals(1, imported)
        assertNotNull(ledger2.get("google-photos-default", sha))
        assertTrue(ledger2.exportCsv().contains(sha))
    }

    @Test fun testWebDashboardAuthAndEndpoints() {
        val dir = temp.newFolder("web")
        val ledger = LedgerStore(dir)
        val logs = DiagnosticLog()
        logs.info("TEST", "token=0123456789abcdef0123456789abcdef should be redacted")
        assertFalse(logs.exportText().contains("0123456789abcdef"))

        val port = 18788
        val server = WebDashboardServer(
            port = port,
            bindLocalOnly = true,
            accessToken = "secret-test-tok",
            snapshotProvider = {
                DashboardSnapshot(
                    version = LANTERN_VERSION, deviceName = "A70-Test", mode = "Hub",
                    status = "Listening", uptime = "0m 5s", localIps = listOf("127.0.0.1"),
                    pairedDevices = listOf("Xiaomi12Pro"), batteryPercent = 85, charging = true,
                    temperatureC = 32.0, activeTransfer = TransferProgress(), ledgerStats = ledger.stats(),
                    storage = StorageSnapshot(), cloudCapability = "USER_ASSISTED",
                    cloudLimitation = "API limited", cleanupSchedule = "Every 5 hours",
                    nextCleanupAt = 0L, lastCleanupAt = 0L, autoSyncEnabled = true,
                    lastError = "", history = emptyList(), cleanupHistory = emptyList()
                )
            },
            ledgerProvider = { ledger },
            logsProvider = { logs }
        )
        server.start()
        try {
            // Unauthorized request must fail with 401
            val unauth = URL("http://127.0.0.1:$port/api/overview").openConnection() as HttpURLConnection
            assertEquals(401, unauth.responseCode)

            // Authorized request must succeed with 200
            val auth = URL("http://127.0.0.1:$port/api/health").openConnection() as HttpURLConnection
            auth.setRequestProperty("X-Lantern-Token", "secret-test-tok")
            assertEquals(200, auth.responseCode)
            val body = auth.inputStream.bufferedReader().readText()
            assertTrue(body.contains("\"ok\":true"))
        } finally {
            server.close()
        }
    }
}
