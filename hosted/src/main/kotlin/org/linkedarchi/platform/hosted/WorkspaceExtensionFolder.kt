package org.linkedarchi.platform.hosted

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/**
 * An integrator's folder beside the Workspace's build (`linked-archi.workspace-delivery.extension-directory`): the
 * stylesheet, module and files the Workspace page loads with the Workspace. It is the operator's, as the archive is.
 * Files are read at each request, so that a change shows on the next reload of the page.
 */
internal class WorkspaceExtensionFolder(directory: Path) {
    private val root: Path = run {
        require(Files.isDirectory(directory)) { "The Workspace extension directory $directory is not a folder." }
        directory.toRealPath()
    }

    /** Whether the folder has [path] as a file the page may load. */
    fun has(path: String): Boolean = resolve(path) != null

    /** The bytes of [path], or null where the folder has no such file the page may load. */
    fun read(path: String): ByteArray? {
        val file = resolve(path) ?: return null
        val bytes = try {
            Files.newInputStream(file).use { it.readNBytes(FILE_LIMIT + 1) }
        } catch (_: IOException) {
            return null
        }
        return bytes.takeIf { it.size <= FILE_LIMIT }
    }

    // A regular file inside the folder by its real path: a link may point within the folder, never out of it. A name
    // starting with a dot is not served, so that the folder can hold an editor's or a tool's files beside the rest.
    private fun resolve(path: String): Path? {
        if (path.length > PATH_LIMIT || !path.split('/').all { segment.matches(it) }) return null
        val real = try {
            root.resolve(path).toRealPath()
        } catch (_: IOException) {
            return null
        }
        return real.takeIf { it.startsWith(root) && Files.isRegularFile(it) }
    }

    private companion object {
        const val FILE_LIMIT = 16 * 1024 * 1024
        const val PATH_LIMIT = 512
        val segment = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")
    }
}
