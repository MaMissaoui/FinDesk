package de.findesk.util

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

/**
 * [AppPaths.resolveDocument] turns a stored path (a value from the database, possibly from someone else's
 * backup) into a path inside the current documents folder, without ever touching the file system.
 */
class AppPathsTest {
    @TempDir
    lateinit var tmp: File

    private var previousHome: String? = null

    @BeforeEach
    fun pointHomeAtTmp() {
        previousHome = System.getProperty("findesk.home")
        System.setProperty("findesk.home", tmp.absolutePath)
    }

    @AfterEach
    fun restoreHome() {
        if (previousHome == null) System.clearProperty("findesk.home") else System.setProperty("findesk.home", previousHome)
    }

    @Test
    fun `an existing file outside the documents folder is not returned`() {
        val documentsDir = AppPaths.documentsDir
        val outside = File(tmp, "elsewhere-secret.pdf").apply { writeText("secret") }

        val resolved = AppPaths.resolveDocument(outside.absolutePath)

        assertEquals(File(documentsDir, "elsewhere-secret.pdf"), resolved)
        assertFalse(resolved == outside, "the stored location is never followed")
        assertTrue(outside.isFile, "the file outside is untouched")
    }

    @Test
    fun `both separators resolve into the documents folder on every os`() {
        val documentsDir = AppPaths.documentsDir

        assertEquals(File(documentsDir, "x.pdf"), AppPaths.resolveDocument("/a/b/x.pdf"))
        assertEquals(File(documentsDir, "x.pdf"), AppPaths.resolveDocument("C:\\a\\x.pdf"))
        assertEquals(File(documentsDir, "x.pdf"), AppPaths.resolveDocument("\\\\server\\share\\x.pdf"))
    }

    @Test
    fun `dot, empty and trailing segments stay inside the documents folder`() {
        val documentsDir = AppPaths.documentsDir
        for (stored in listOf("..", "a/..", "", "a/b/", "C:\\", "a\\..\\..", "\u0000.pdf")) {
            val resolved = AppPaths.resolveDocument(stored)
            assertEquals(documentsDir, resolved.parentFile, "'$stored' resolved to $resolved")
            assertFalse(resolved.name in listOf(".", ".."), "'$stored' resolved to $resolved")
        }
    }
}
