package de.findesk.util

import java.io.File

/**
 * Where FinDesk keeps its data: the `FINDESK_HOME` environment variable or `findesk.home` system property
 * (e.g. for a portable install or tests), otherwise `~/.findesk`. Each profile has its own data directory.
 */
object AppPaths {
    /** Holds the default profile's data and `profiles/` with the others (see [ProfileStore]). */
    val rootDir: File
        get() = (System.getProperty("findesk.home") ?: System.getenv("FINDESK_HOME"))?.takeIf { it.isNotBlank() }?.let(::File)
            ?: File(System.getProperty("user.home"), ".findesk")

    /**
     * The open profile; null is the default profile. Set in `main` before the database is opened, and changed only by
     * [ProfileSwitch.closeAndActivate], after the previous profile's database is closed and before the next one is
     * unlocked.
     */
    @Volatile
    var activeProfile: String? = null

    /** The active profile's data: findesk.db, documents/ and passports/. */
    val dataDir: File
        get() = activeProfile?.let { ProfileStore.profileDir(rootDir, it) } ?: rootDir

    val documentsDir: File get() = File(dataDir, "documents")

    /**
     * Resolves a stored document path for display and opening. The stored value comes from the database, and a
     * restored backup can come from another machine — or another person — so it is never followed or even probed
     * (on Windows, merely asking about a `\\server\share` path contacts that server). Documents always live flat
     * in [documentsDir] under a UUID-prefixed name, so only the last path segment is used: the result is always
     * inside [documentsDir], on every OS (both separators, because a database can come from another OS).
     */
    fun resolveDocument(storedPath: String): File {
        val name = storedPath.substringAfterLast('/').substringAfterLast('\\')
        // A name FinDesk never stores; never throw, whatever the database holds
        if (name.isEmpty() || name == "." || name == ".." || name.contains('\u0000')) {
            return File(documentsDir, "invalid-document")
        }
        return File(documentsDir, name)
    }
}
