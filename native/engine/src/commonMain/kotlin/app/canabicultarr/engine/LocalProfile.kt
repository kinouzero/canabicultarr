package app.canabicultarr.engine

import kotlin.uuid.Uuid
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem

/** The host supplies stable local IDs after pairing. Names and URLs never become paths. */
class ProfileKey private constructor(internal val folder: String) {
    companion object {
        val Default = ProfileKey("")
        fun local(id: Uuid) = ProfileKey("local-$id")
        fun remote(server: Uuid, account: Uuid) = ProfileKey("server-$server-$account")

        internal fun parse(value: String): ProfileKey? {
            val parts = value.split(':')
            return try {
                when {
                    parts.size == 2 && parts[0] == "local" -> local(Uuid.parse(parts[1]))
                    parts.size == 3 && parts[0] == "server" -> remote(Uuid.parse(parts[1]), Uuid.parse(parts[2]))
                    else -> null
                }
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }

    internal fun directory(root: String): Path {
        val parent = Path(root)
        require(parent.isAbsolute)
        return if (folder.isEmpty()) parent else parent.profileDirectory(folder)
    }
}

internal fun Path.profileDirectory(name: String): Path {
    val directory = Path(this, name)
    SystemFileSystem.createDirectories(directory)
    val resolved = SystemFileSystem.resolve(directory)
    // Kotlin/Native joins with '/' even when Windows resolves to backslashes.
    check(resolved.parent == SystemFileSystem.resolve(this) && resolved.name == name)
    return resolved
}
