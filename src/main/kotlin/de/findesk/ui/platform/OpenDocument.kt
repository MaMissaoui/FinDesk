package de.findesk.ui.platform

import de.findesk.document.DocumentService
import java.awt.Desktop
import java.io.File

/**
 * Whether "Open" may hand [file] to the OS. The documents folder is reachable through a restored backup, so a
 * file there is only opened when it looks like a document FinDesk itself could have stored.
 */
internal fun isOpenableDocument(file: File): Boolean = file.isFile && file.extension.lowercase() in DocumentService.SUPPORTED_EXTENSIONS

/** Opens [file] with the OS's default application, on a background thread like [revealInFileManager]. */
internal fun openDocument(file: File) {
    if (!isOpenableDocument(file)) return
    if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
        Thread {
            runCatching { Desktop.getDesktop().open(file) }
        }.start()
    }
}
