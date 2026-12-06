package app.orcadroid

import android.content.Context
import java.io.File
import java.util.zip.ZipInputStream

/** Unpacks assets/profiles.zip into files/resources once per installed APK; returns the resources dir. */
fun unpackProfiles(context: Context): File {
    val root = File(context.filesDir, "resources")
    val stamp = File(root, ".stamp")
    val version = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime.toString()
    if (stamp.isFile && stamp.readText() == version) return root
    root.deleteRecursively()
    val canonicalRoot = root.canonicalPath + File.separator
    ZipInputStream(context.assets.open("profiles.zip").buffered()).use { zip ->
        generateSequence { zip.nextEntry }.filterNot { it.isDirectory }.forEach { entry ->
            val out = File(root, entry.name)
            check(out.canonicalPath.startsWith(canonicalRoot)) { "Bad zip entry ${entry.name}" }
            out.parentFile!!.mkdirs()
            out.outputStream().use { zip.copyTo(it) }
        }
    }
    stamp.writeText(version) // last, so an interrupted unpack is redone
    return root
}
