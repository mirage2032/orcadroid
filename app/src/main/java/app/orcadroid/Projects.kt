package app.orcadroid

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import java.io.File

/**
 * Orca's File > Recent projects: the last 3MF projects opened or saved, kept as "uri\tname" lines in [prefs], newest
 * first, with Android's lasting permission to reopen each.
 */
class RecentProjects(private val context: Context, private val prefs: SharedPreferences, private val max: () -> Int) {
    /** Bumped when the list changes, so Home reads it again. */
    var revision by mutableIntStateOf(0)
        private set

    fun list(): List<Pair<Uri, String>> =
        prefs.getString(KEY, "").orEmpty().lines().filter { '\t' in it }
            .map { Uri.parse(it.substringBefore('\t')) to it.substringAfter('\t') }

    private fun save(list: List<Pair<Uri, String>>) {
        // Documents that leave the list give their permission back (Android caps how many an app keeps).
        list().filter { old -> list.none { it.first == old.first } }
            .forEach { runCatching { context.contentResolver.releasePersistableUriPermission(it.first, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        prefs.edit().putString(KEY, list.joinToString("\n") { "${it.first}\t${it.second}" }).apply()
        revision++
    }

    /** Keeps a project document to reopen later: Android's lasting permission, then first in the list (Orca's "Maximum recent files"). */
    fun remember(uri: Uri, write: Boolean = false) {
        val resolver = context.contentResolver
        val name = runCatching { // throws when the permission is gone (a recent project after a reinstall)
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: return
        if (!name.endsWith(".3mf", true)) return
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        if (runCatching { resolver.takePersistableUriPermission(uri, flags) }.isFailure) return
        thumbnailCache(uri).delete() // opened or saved again: its picture may have changed
        save((listOf(uri to name) + list().filter { it.first != uri }).take(max()))
    }

    /** A project that was moved or deleted, or whose permission is gone, leaves the list. */
    fun forget(uri: Uri) = save(list().filter { it.first != uri })

    fun clear() = save(emptyList())

    /**
     * Orca's recent project picture: the first plate's thumbnail it stores in the 3MF (Metadata/plate_1.png). Taken out
     * once into the cache (an empty file when the project has none). ZipFile, not ZipInputStream: Orca stores the
     * pictures uncompressed with a trailing data descriptor, which ZipInputStream refuses, and ZipFile needs a file.
     */
    fun thumbnail(uri: Uri): Bitmap? = runCatching {
        val png = thumbnailCache(uri)
        if (!png.exists()) {
            png.parentFile!!.mkdirs()
            val tmp = File.createTempFile("project", ".3mf", png.parentFile) // the cards load at the same time
            context.contentResolver.openInputStream(uri)!!.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            try {
                java.util.zip.ZipFile(tmp).use { z ->
                    val bytes = z.getEntry("Metadata/plate_1.png")?.let { e -> z.getInputStream(e).use { it.readBytes() } }
                    png.writeBytes(bytes ?: ByteArray(0))
                }
            } finally { tmp.delete() }
        }
        if (png.length() == 0L) null else BitmapFactory.decodeFile(png.path)
    }.getOrNull()

    private fun thumbnailCache(uri: Uri) = File(context.cacheDir, "recent/${uri.toString().hashCode().toUInt()}.png")

    private companion object { const val KEY = "recent_projects" }
}

/**
 * The file of Orca's backup (export_3mf with SaveStrategy::Backup): the project with its name, in app storage, to
 * offer at the next start when the app stopped with unsaved changes. When to write it is MainActivity's decision.
 */
class ProjectBackup(filesDir: File) {
    private val dir = File(filesDir, "backup")
    val file = File(dir, "project.3mf")

    fun exists() = file.exists()

    fun delete() { file.delete() }

    /** Saves the loaded project as the backup; whole or not at all, if the app dies while writing. */
    fun write(name: String) {
        dir.mkdirs()
        val tmp = File(dir, "project.tmp")
        Native.saveProject(tmp.path, emptyArray())
        File(dir, "name").writeText(name)
        tmp.renameTo(file)
    }

    /** The backed up project's name, "plate" when unknown. */
    fun name(): String = runCatching { File(dir, "name").readText() }.getOrNull()?.ifBlank { null } ?: "plate"
}
