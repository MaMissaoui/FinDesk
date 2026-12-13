package de.findesk.data

import de.findesk.TestData
import de.findesk.data.backup.BackupService
import de.findesk.data.database.DatabaseCrypto
import de.findesk.data.database.DatabaseFactory
import de.findesk.i18n.AppStrings
import de.findesk.i18n.StringKey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileOutputStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.time.LocalDate
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class BackupServiceTest {
    @TempDir
    lateinit var tmp: File

    /** Windows can't delete a file that is still open, so [tmp] could not be cleaned up there. */
    @AfterEach
    fun closeDatabase() = DatabaseFactory.close()

    @Test
    fun `backup and restore round trip keeps the replaced data`() {
        val dataDir = File(tmp, "data").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        val data = TestData()
        val acc = data.account()
        data.txn(acc, LocalDate.of(2026, 1, 1), "-10.00", partner = "Before backup")
        File(dataDir, "documents").mkdirs()
        File(dataDir, "documents/receipt.pdf").writeText("pdf-bytes")
        File(dataDir, "passports").mkdirs()
        File(dataDir, "passports/bank-1.dat").writeText("passport")

        val service = BackupService(dataDir)
        val backup = File(tmp, "backup.zip")
        val info = service.createBackup(backup)
        assertEquals(1, info.transactions)
        assertEquals(1, info.documents)
        assertEquals(info.transactions, service.inspect(backup).transactions)

        // Changes after the backup
        data.txn(acc, LocalDate.of(2026, 2, 1), "-20.00", partner = "After backup")
        File(dataDir, "documents/new.pdf").writeText("new")

        service.stageRestore(backup)
        assertTrue(service.hasPendingRestore)
        assertEquals(2, data.transactionRepo.findItems().size, "nothing changes before restart")

        // Restart: the old process is gone, so its database is closed before the restore is applied
        DatabaseFactory.close()
        DatabaseFactory.init(dataDir.absolutePath)
        val previous = DatabaseFactory.restoredFrom!!
        assertFalse(service.hasPendingRestore)
        assertEquals(listOf("Before backup"), TestData().transactionRepo.findItems().map { it.partnerName })
        assertEquals("pdf-bytes", File(dataDir, "documents/receipt.pdf").readText())
        assertFalse(File(dataDir, "documents/new.pdf").exists())
        assertEquals("passport", File(dataDir, "passports/bank-1.dat").readText())
        assertTrue(File(previous, "documents/new.pdf").exists(), "replaced data is kept")
        assertTrue(File(previous, BackupService.DB_NAME).exists())
    }

    @Test
    fun `restore moves a hot rollback journal aside`() {
        val dataDir = File(tmp, "d-journal").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        val data = TestData()
        val acc = data.account()
        data.txn(acc, LocalDate.of(2026, 1, 1), "-10.00", partner = "Before backup")
        val service = BackupService(dataDir)
        val backup = File(tmp, "journal.zip")
        service.createBackup(backup)

        service.stageRestore(backup)
        val journal = File(dataDir, "${BackupService.DB_NAME}-journal")
        val journalBytes = byteArrayOf(0x01, 0x02, 0x03)
        journal.writeBytes(journalBytes)

        DatabaseFactory.close()
        val previous = service.applyPendingRestore()

        assertNotNull(previous)
        assertFalse(journal.exists(), "the old database's journal must not stay next to the restored database")
        assertArrayEquals(journalBytes, File(previous!!, "${BackupService.DB_NAME}-journal").readBytes())
        DatabaseFactory.init(dataDir.absolutePath)
        assertEquals(listOf("Before backup"), TestData().transactionRepo.findItems().map { it.partnerName })
    }

    @Test
    @Timeout(60)
    fun `a backup saved inside documents does not include itself`() {
        val dataDir = File(tmp, "d-self").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val documentsDir = File(dataDir, "documents").apply { mkdirs() }
        File(documentsDir, "receipt.pdf").writeText("pdf-bytes")
        val service = BackupService(dataDir)
        val target = File(documentsDir, "backup.zip")

        repeat(2) {
            service.createBackup(target)

            val entries = ZipFile(target).use { zip -> zip.entries().asSequence().map { it.name }.toSet() }
            assertEquals(setOf(BackupService.MANIFEST, BackupService.DB_NAME, "documents/receipt.pdf"), entries)
            assertTrue(entries.none { it.endsWith(".zip.tmp") })
            assertFalse(entries.contains("documents/backup.zip"))
            assertTrue(
                documentsDir.listFiles().orEmpty().none { it.name.startsWith("findesk-backup") && it.name.endsWith(".zip.tmp") },
                "no temporary ZIP left in documents/",
            )
        }
    }

    @Test
    fun `restored files and directories are owner-only on POSIX`() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))

        val dataDir = File(tmp, "d-restore-owner").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        File(dataDir, "documents").mkdirs()
        File(dataDir, "documents/receipt.pdf").writeText("pdf-bytes")
        File(dataDir, "passports").mkdirs()
        File(dataDir, "passports/bank-1.dat").writeText("passport")
        val service = BackupService(dataDir)
        val backup = File(tmp, "restore-owner.zip")
        service.createBackup(backup)

        service.stageRestore(backup)
        DatabaseFactory.init(dataDir.absolutePath) // applies the staged restore

        val notOwnerOnly = setOf(
            PosixFilePermission.GROUP_READ,
            PosixFilePermission.GROUP_WRITE,
            PosixFilePermission.GROUP_EXECUTE,
            PosixFilePermission.OTHERS_READ,
            PosixFilePermission.OTHERS_WRITE,
            PosixFilePermission.OTHERS_EXECUTE,
        )
        fun assertOwnerOnly(file: File) {
            val permissions = Files.getPosixFilePermissions(file.toPath())
            assertTrue(permissions.none { it in notOwnerOnly }, "$file has $permissions")
        }
        assertOwnerOnly(File(dataDir, "documents/receipt.pdf"))
        assertOwnerOnly(File(dataDir, "passports/bank-1.dat"))
        assertOwnerOnly(File(dataDir, BackupService.DB_NAME))
        assertOwnerOnly(File(dataDir, "documents"))
        assertOwnerOnly(File(dataDir, "passports"))
    }

    @Test
    fun `documents still work after restoring into a different data directory`() {
        val oldDir = File(tmp, "old-home").apply { mkdirs() }
        val newDir = File(tmp, "new-home").apply { mkdirs() }
        val previous = System.getProperty("findesk.home")
        try {
            System.setProperty("findesk.home", oldDir.absolutePath)
            DatabaseFactory.init(oldDir.absolutePath)
            val oldDocs = File(oldDir, "documents").apply { mkdirs() }
            val stored = File(oldDocs, "1234-uuid_receipt.png").apply { writeText("png") }
            TestData().documentRepo.create("receipt.png", stored.absolutePath, "image/png")
            val backup = File(tmp, "move.zip")
            BackupService(oldDir).createBackup(backup)
            oldDir.deleteRecursively() // e.g. a new machine

            System.setProperty("findesk.home", newDir.absolutePath)
            BackupService(newDir).stageRestore(backup)
            DatabaseFactory.init(newDir.absolutePath)

            val doc = TestData().documentRepo.findItems().single()
            assertTrue(File(doc.filePath).exists(), "resolved to ${doc.filePath}")
            assertTrue(doc.filePath.startsWith(newDir.canonicalPath) || doc.filePath.startsWith(newDir.absolutePath))
            assertNotNull(de.findesk.document.DocumentPreview.render(File(doc.filePath)) ?: Unit)

            val service = de.findesk.document.DocumentService(
                ocrService = de.findesk.document.OcrService(engine = null),
                documentsDir = File(newDir, "documents"),
            )
            kotlinx.coroutines.runBlocking { assertTrue(service.deleteDocument(doc.id)) }
            assertFalse(File(doc.filePath).exists(), "file deleted from the new location")
        } finally {
            if (previous == null) System.clearProperty("findesk.home") else System.setProperty("findesk.home", previous)
        }
    }

    private fun zip(file: File, entries: Map<String, String>) = file.also {
        ZipOutputStream(FileOutputStream(it)).use { z ->
            entries.forEach { (name, content) ->
                z.putNextEntry(ZipEntry(name))
                z.write(content.toByteArray())
                z.closeEntry()
            }
        }
    }

    /** Unzips [backup], applies [statements] to its database and zips it up again as a backup. */
    private fun backupWithPatchedDb(name: String, passphrase: String?, vararg statements: String): File {
        val dataDir = File(tmp, "d-$name").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath, passphrase)
        TestData().account()
        val backup = File(tmp, "$name.zip")
        BackupService(dataDir).createBackup(backup)

        val unpacked = File(tmp, "unpacked-$name").apply { mkdirs() }
        ZipFile(backup).use { zip ->
            zip.entries().asSequence().forEach { entry ->
                val out = File(unpacked, entry.name)
                out.parentFile.mkdirs()
                zip.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } }
            }
        }
        DatabaseCrypto.open(File(unpacked, BackupService.DB_NAME), passphrase).use { c ->
            c.createStatement().use { st -> statements.forEach { st.execute(it) } }
        }
        val modified = File(tmp, "$name-modified.zip")
        ZipOutputStream(FileOutputStream(modified)).use { z ->
            unpacked.walkTopDown().filter { it.isFile }.forEach { f ->
                z.putNextEntry(ZipEntry(f.relativeTo(unpacked).path.replace(File.separatorChar, '/')))
                f.inputStream().use { it.copyTo(z) }
                z.closeEntry()
            }
        }
        return modified
    }

    @Test
    fun `a backup whose database carries views, triggers or virtual tables is refused`() {
        val cases = mapOf(
            "view" to arrayOf("CREATE VIEW sneaky AS SELECT 1"),
            "trigger" to arrayOf("CREATE TRIGGER t AFTER INSERT ON accounts BEGIN SELECT 1; END"),
            "fts5 virtual table" to arrayOf("CREATE VIRTUAL TABLE fts USING fts5(content)"),
            "accounts replaced by a view" to arrayOf("DROP TABLE accounts", "CREATE VIEW accounts AS SELECT 1 AS id"),
        )
        cases.forEach { (name, statements) ->
            val backup = backupWithPatchedDb(name, null, *statements)
            val target = File(tmp, "restore-$name").apply { mkdirs() }
            val service = BackupService(target)

            val error = assertThrows<IllegalArgumentException>(name) { service.stageRestore(backup) }

            assertEquals(AppStrings[StringKey.ErrorBackupUnexpectedSchema], error.message, name)
            assertFalse(service.hasPendingRestore, "failed staging leaves nothing behind ($name)")
        }
    }

    @Test
    fun `an encrypted backup with a view is refused through its passphrase`() {
        val backupPass = "backup passphrase"
        val backup = backupWithPatchedDb("enc-view", backupPass, "CREATE VIEW sneaky AS SELECT 1")
        // The live database runs under another key, so the restore needs backupPassphrase
        DatabaseFactory.init(File(tmp, "d-live-other-key").apply { mkdirs() }.absolutePath, "current passphrase")

        try {
            val error = assertThrows<IllegalArgumentException> {
                BackupService(File(tmp, "d-enc-restore").apply { mkdirs() }).stageRestore(backup, backupPass)
            }

            assertEquals(AppStrings[StringKey.ErrorBackupUnexpectedSchema], error.message)
            assertFalse(BackupService(File(tmp, "d-enc-restore")).hasPendingRestore)
        } finally {
            // Later tests in this JVM open their own plaintext databases; don't leave a keyed pool behind
            DatabaseFactory.init(File(tmp, "d-enc-restore").apply { mkdirs() }.absolutePath)
        }
    }

    @Test
    fun `a leftover restore-staging directory is deleted and never applied`() {
        val dataDir = File(tmp, "d-staging-left").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        val data = TestData()
        val acc = data.account()
        data.txn(acc, LocalDate.of(2026, 3, 1), "-5.00", partner = "Live data")
        val service = BackupService(dataDir)

        // A process death between unpack and validation: restore-staging/ holds a readable database
        val otherDir = File(tmp, "d-staging-other").apply { mkdirs() }
        DatabaseFactory.init(otherDir.absolutePath)
        val other = TestData()
        val otherAcc = other.account()
        other.txn(otherAcc, LocalDate.of(2026, 4, 1), "-7.00", partner = "Staged, never applied")
        val otherBackup = File(tmp, "staging-other.zip")
        BackupService(otherDir).createBackup(otherBackup)
        val staging = File(dataDir, BackupService.STAGING_DIR).apply { mkdirs() }
        ZipFile(otherBackup).use { zip ->
            zip.getInputStream(zip.getEntry(BackupService.DB_NAME)).use { input ->
                File(staging, BackupService.DB_NAME).outputStream().use { output -> input.copyTo(output) }
            }
        }

        DatabaseFactory.init(dataDir.absolutePath) // the next start applies only a validated restore-pending

        assertNull(DatabaseFactory.restoredFrom)
        assertFalse(staging.exists(), "leftover staging is deleted, never applied")
        assertTrue(dataDir.listFiles().orEmpty().none { it.name.startsWith(BackupService.PRE_RESTORE_PREFIX) }, "nothing was replaced")
        assertEquals(listOf("Live data"), TestData().transactionRepo.findItems().map { it.partnerName })
    }

    @Test
    fun `a successful stageRestore leaves only restore-pending, a rejected one neither`() {
        val dataDir = File(tmp, "d-stage-lifecycle").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val service = BackupService(dataDir)
        val backup = File(tmp, "lifecycle.zip")
        service.createBackup(backup)

        service.stageRestore(backup)

        assertTrue(File(dataDir, BackupService.PENDING_DIR).isDirectory, "the validated backup is pending")
        assertFalse(File(dataDir, BackupService.STAGING_DIR).exists(), "staging became pending by one rename")

        val rejected = backupWithPatchedDb("lifecycle-reject", null, "CREATE VIEW sneaky AS SELECT 1")

        assertThrows<IllegalArgumentException> { service.stageRestore(rejected) }

        assertFalse(File(dataDir, BackupService.PENDING_DIR).exists(), "a rejected restore stages nothing")
        assertFalse(File(dataDir, BackupService.STAGING_DIR).exists(), "a rejected restore leaves no staging")
    }

    @Test
    fun `a hand-written sqlite_master row is rejected by the allowlist`() {
        // type='table' with a VIRTUAL TABLE statement whose prefix hides behind an SQL comment: a blocklist on
        // known-bad types and prefixes passes it, and the next query runs the fts5 constructor. The real
        // virtual table is created first so its shadow tables exist; only the sqlite_master row is hand-written.
        val backup = backupWithPatchedDb(
            "crafted-row",
            null,
            "DROP TABLE accounts",
            "CREATE VIRTUAL TABLE accounts USING fts5(x)",
            "PRAGMA writable_schema = ON",
            "DELETE FROM sqlite_master WHERE name = 'accounts'",
            "INSERT INTO sqlite_master VALUES('table', 'accounts', 'accounts', 0, 'CREATE /**/ VIRTUAL TABLE accounts USING fts5(x)')",
            "PRAGMA writable_schema = OFF",
        )
        val dataDir = File(tmp, "d-crafted-row").apply { mkdirs() }
        val service = BackupService(dataDir)

        val error = assertThrows<IllegalArgumentException> { service.stageRestore(backup) }

        assertEquals(AppStrings[StringKey.ErrorBackupUnexpectedSchema], error.message)
        assertFalse(service.hasPendingRestore)
    }

    @Test
    fun `a database after ANALYZE and with an AUTOINCREMENT table still passes the allowlist`() {
        val backup = backupWithPatchedDb(
            "analyze-autoinc",
            null,
            "CREATE TABLE counters(id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT)",
            "INSERT INTO counters(label) VALUES ('counted')",
            "ANALYZE",
        )
        val dataDir = File(tmp, "d-analyze-autoinc").apply { mkdirs() }
        val service = BackupService(dataDir)

        service.stageRestore(backup)

        assertTrue(service.hasPendingRestore)
        // ANALYZE adds sqlite_stat1 and AUTOINCREMENT adds sqlite_sequence: both are ordinary tables and pass
        val names = DatabaseCrypto.open(File(File(dataDir, BackupService.PENDING_DIR), BackupService.DB_NAME), null).use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE name IN ('sqlite_stat1', 'sqlite_sequence')").use { rs ->
                    generateSequence { if (rs.next()) rs.getString(1) else null }.toSet()
                }
            }
        }
        assertEquals(setOf("sqlite_stat1", "sqlite_sequence"), names)
    }

    @Test
    fun `a view of chained CTEs is rejected before anything compiles it`() {
        // CVE-2026-119371: a query over this view expands 30 000 chained CTEs and overflows the C stack,
        // killing the JVM. The test passes only because the schema check runs before any other query, which
        // is what proves the ordering.
        val bomb = StringBuilder("CREATE VIEW accounts AS WITH x0 AS (SELECT 1 AS n)")
        repeat(29_999) { i -> bomb.append(", x${i + 1} AS (SELECT * FROM x$i)") }
        bomb.append(" SELECT * FROM x29999")
        val backup = backupWithPatchedDb(
            "cte-bomb",
            null,
            "DROP TABLE accounts",
            "PRAGMA writable_schema = ON",
            "INSERT INTO sqlite_master VALUES('view', 'accounts', 'accounts', 0, '$bomb')",
            "PRAGMA writable_schema = OFF",
        )
        val dataDir = File(tmp, "d-cte-bomb").apply { mkdirs() }
        val service = BackupService(dataDir)

        val error = assertThrows<IllegalArgumentException> { service.stageRestore(backup) }

        assertEquals(AppStrings[StringKey.ErrorBackupUnexpectedSchema], error.message)
        assertFalse(service.hasPendingRestore)
    }

    @Test
    fun `a backup with an oversized manifest is refused`() {
        val dataDir = File(tmp, "d-big-manifest").apply { mkdirs() }
        val service = BackupService(dataDir)
        val big = zip(
            File(tmp, "big-manifest.zip"),
            mapOf(BackupService.MANIFEST to "created=" + "x".repeat(70 * 1024), BackupService.DB_NAME to "x"),
        )

        val error = assertThrows<IllegalArgumentException> { service.inspect(big) }

        assertEquals("Not a FinDesk backup (manifest too large)", error.message)
    }

    @Test
    fun `opening a database turns trusted_schema off`() {
        val dataDir = File(tmp, "d-trusted").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)

        val pragma = DatabaseCrypto.open(DatabaseFactory.databaseFile(dataDir), null).use { c ->
            c.createStatement().use { st ->
                st.executeQuery("PRAGMA trusted_schema").use { rs -> if (rs.next()) rs.getInt(1) else -1 }
            }
        }

        assertEquals(0, pragma, "PRAGMA trusted_schema is off on every connection DatabaseCrypto.open makes")
    }

    @Test
    fun `rejects foreign zips and path traversal`() {
        val dataDir = File(tmp, "d2").apply { mkdirs() }
        val service = BackupService(dataDir)

        assertThrows<IllegalArgumentException> { service.inspect(zip(File(tmp, "random.zip"), mapOf("a.txt" to "x"))) }

        val evil = zip(
            File(tmp, "evil.zip"),
            mapOf("findesk-backup.properties" to "created=x", "findesk.db" to "x", "documents/../../escape.txt" to "pwned"),
        )
        assertThrows<IllegalArgumentException> { service.stageRestore(evil) }
        assertFalse(File(tmp, "escape.txt").exists())
        assertFalse(service.hasPendingRestore, "failed staging leaves nothing behind")

        val corrupt = zip(File(tmp, "corrupt.zip"), mapOf("findesk-backup.properties" to "created=x", "findesk.db" to "not a database"))
        assertThrows<Exception> { service.stageRestore(corrupt) }
        assertFalse(service.hasPendingRestore)
    }

    @Test
    fun `a staged restore can be cancelled`() {
        val dataDir = File(tmp, "d3").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val service = BackupService(dataDir)
        val backup = File(tmp, "b.zip")
        service.createBackup(backup)
        service.stageRestore(backup)
        service.cancelPendingRestore()
        assertFalse(service.hasPendingRestore)
        DatabaseFactory.init(dataDir.absolutePath)
        assertNull(DatabaseFactory.restoredFrom)
    }

    @Test
    fun `a restore that unpacks more than the cap is rejected`() {
        val dataDir = File(tmp, "d4").apply { mkdirs() }
        val big = zip(
            File(tmp, "big.zip"),
            mapOf("findesk-backup.properties" to "created=x", "findesk.db" to "x", "documents/a.pdf" to "a".repeat(600), "documents/b.pdf" to "b".repeat(600)),
        )

        val error = assertThrows<IllegalArgumentException> { BackupService(dataDir, maxRestoreBytes = 1_000).stageRestore(big) }

        assertEquals("Backup is too large to restore", error.message)
        assertFalse(BackupService(dataDir).hasPendingRestore, "failed staging leaves nothing behind")
    }

    @Test
    fun `a backup that could not be restored is refused`() {
        val dataDir = File(tmp, "d6").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        File(dataDir, "documents").mkdirs()
        File(dataDir, "documents/scan.pdf").writeBytes(ByteArray(64 * 1024))
        val target = File(tmp, "b6.zip")

        val error = assertThrows<IllegalArgumentException> { BackupService(dataDir, maxRestoreBytes = 32 * 1024).createBackup(target) }

        assertEquals("Backup is too large to restore", error.message)
        assertFalse(target.exists())
        assertTrue(dataDir.listFiles()!!.none { it.name.endsWith(".db.tmp") }, "temporary copy removed")
    }

    @Test
    fun `the backup's temporary database copy stays out of the shared temp dir`() {
        val dataDir = File(tmp, "d5").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val seen = mutableListOf<String>()
        val service = BackupService(dataDir, connect = { file ->
            DatabaseFactory.rawConnection(file).also { seen += file.parentFile.canonicalPath }
        })

        service.createBackup(File(tmp, "b5.zip"))

        assertTrue(seen.isNotEmpty())
        assertTrue(seen.all { it == dataDir.canonicalPath }, "copies opened in $seen")
        assertTrue(dataDir.listFiles()!!.none { it.name.endsWith(".db.tmp") }, "temporary copy removed")
    }

    @Test
    fun `backup file is owner-only on POSIX`() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))

        val dataDir = File(tmp, "d-owner").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val target = File(tmp, "owner-existing.zip")
        target.writeText("old")
        Files.setPosixFilePermissions(target.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.GROUP_READ, PosixFilePermission.OTHERS_READ))

        BackupService(dataDir).createBackup(target)

        val perms = Files.getPosixFilePermissions(target.toPath())
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)
    }

    @Test
    fun `symlinks in content directories are skipped`() {
        val dataDir = File(tmp, "d-symlink").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val documentsDir = File(dataDir, "documents").apply { mkdirs() }
        val outside = File(tmp, "outside-secret.txt").apply { writeText("secret") }
        val link = File(documentsDir, "link.txt")
        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        } catch (e: Exception) {
            assumeTrue(false, "symbolic links not supported")
        }
        File(documentsDir, "regular.txt").writeText("regular")

        val target = File(tmp, "symlink.zip")
        val info = BackupService(dataDir).createBackup(target)

        assertEquals(1, info.documents)
        val entries = ZipFile(target).use { zip -> zip.entries().toList().map { it.name } }
        assertTrue(entries.contains("documents/regular.txt"))
        assertFalse(entries.contains("documents/link.txt"))
    }

    @Test
    fun `failed backup leaves no target and no temp zip on POSIX`() {
        assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"))
        assumeTrue(System.getProperty("user.name") != "root")

        val dataDir = File(tmp, "d-fail").apply { mkdirs() }
        DatabaseFactory.init(dataDir.absolutePath)
        TestData().account()
        val documentsDir = File(dataDir, "documents").apply { mkdirs() }
        val bad = File(documentsDir, "unreadable.pdf").apply { writeText("x") }
        val target = File(tmp, "fail.zip")

        try {
            Files.setPosixFilePermissions(bad.toPath(), emptySet())

            assertThrows<Exception> { BackupService(dataDir).createBackup(target) }

            assertFalse(target.exists(), "target must not exist on failure")
            assertTrue(target.parentFile.listFiles()?.none { it.name.endsWith(".zip.tmp") } ?: true, "no temp zip left behind")
        } finally {
            Files.setPosixFilePermissions(bad.toPath(), setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE))
        }
    }
}
