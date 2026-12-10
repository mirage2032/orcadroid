package app.orcadroid

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipFile

/** The model sites of the tab, with the page each one's button opens; the first is where the tab starts. */
val MODEL_SITES = listOf("Printables" to "https://www.printables.com/", "Thingiverse" to "https://www.thingiverse.com/")
private val SITE_DOMAINS = listOf("printables.com", "thingiverse.com")

/** The links a website's "Open in slicer" button makes (Orca's Downloader::start_download takes the same four). */
private val SLICER_LINK = Regex("^(orcaslicer|prusaslicer|bambustudio|cura)://open/?\\?file=", RegexOption.IGNORE_CASE)

/** The file address a slicer link carries, URL-decoded as Orca's FileGet::escape_url does, or null. */
fun slicerLinkFile(link: String): String? = SLICER_LINK.find(link)?.let { Uri.decode(link.substring(it.range.last + 1)) }
    ?.takeIf { it.startsWith("https://", true) || it.startsWith("http://", true) }

/**
 * Downloads come only from the tab's sites (their pages and file servers: files.printables.com, cdn.thingiverse.com), so
 * a link on another site, or one sent to the app from a browser, cannot make it fetch and parse an arbitrary file. Orca
 * accepts any host.
 */
fun downloadAllowed(url: String): Boolean = runCatching {
    val u = URL(url)
    val host = u.host.lowercase()
    (u.protocol == "https" || u.protocol == "http") && SITE_DOMAINS.any { host == it || host.endsWith(".$it") }
}.getOrDefault(false)

/** A file the plate can take: a model or project (Thingiverse lists PDFs and images among a thing's files). */
fun isModelFile(name: String) = MODEL_FILE.matches(name)

/** A model file found in a downloaded ZIP: its path inside the archive and its size. */
data class ZipModel(val path: String, val size: Long)

/** The files in a ZIP that Orca's FileArchiveDialog lists: models and projects, skipping folders and macOS metadata. */
fun zipModels(zip: File): List<ZipModel> = ZipFile(zip).use { z ->
    z.entries().asSequence().filter { e ->
        !e.isDirectory && !e.name.startsWith("__MACOSX/") && MODEL_FILE.matches(e.name)
    }.map { ZipModel(it.name, it.size) }.toList()
}

private val MODEL_FILE = Regex(".*\\.(stl|3mf|obj|amf|step|stp|svg|drc)", RegexOption.IGNORE_CASE)

/**
 * Unpacks [entries] of [zip] into [dir], each under its own file name (a hostile "../" path cannot leave [dir]).
 * shortcut: two entries with the same name in different folders overwrite each other.
 */
fun unzipModels(zip: File, entries: List<String>, dir: File): List<File> = ZipFile(zip).use { z ->
    dir.mkdirs()
    entries.mapNotNull { name ->
        val entry = z.getEntry(name) ?: return@mapNotNull null
        File(dir, File(name).name).also { out -> z.getInputStream(entry).use { input -> out.outputStream().use { input.copyTo(it) } } }
    }
}

private const val MAX_DOWNLOAD = 1L shl 30 // Orca's FileGet limit: 1 GB

/**
 * Fetches [url] into [dir] as Orca's FileGet: the file name the server gives (Content-Disposition), else the address's.
 * The tab's sign-in goes along (its cookies, per host, also across redirects) so files that need an account download too.
 * [progress] gets 0..1, or -1 while the size is unknown.
 */
fun downloadFile(url: String, dir: File, userAgent: String?, progress: (Float) -> Unit, cancelled: () -> Boolean): File {
    var address = url
    repeat(6) {
        if (!downloadAllowed(address)) error("Not a Printables or Thingiverse address: ${URL(address).host}")
        val conn = URL(address).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false // followed here, so each host only gets its own cookies
        conn.connectTimeout = 15000; conn.readTimeout = 30000
        CookieManager.getInstance().getCookie(address)?.let { conn.setRequestProperty("Cookie", it) }
        userAgent?.let { conn.setRequestProperty("User-Agent", it) }
        try {
            val code = conn.responseCode
            if (code in 300..399) { address = URL(URL(address), conn.getHeaderField("Location") ?: error("HTTP $code")).toString(); return@repeat }
            if (code !in 200..299) error("HTTP $code from ${URL(address).host}")
            val size = conn.contentLengthLong
            if (size > MAX_DOWNLOAD) error("The file is larger than 1 GB")
            val name = fileName(conn.getHeaderField("Content-Disposition"), conn.url.path)
            dir.mkdirs()
            val file = File(dir, name)
            conn.inputStream.use { input ->
                file.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    while (true) {
                        if (cancelled()) { file.delete(); error("Download cancelled") }
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done > MAX_DOWNLOAD) { file.delete(); error("The file is larger than 1 GB") }
                        progress(if (size > 0) done.toFloat() / size else -1f)
                    }
                }
            }
            return file
        } finally { conn.disconnect() }
    }
    error("Too many redirects")
}

/** Where [url] redirects to, asked with the browser's own [headers] for it and the tab's cookies (worker thread). */
private fun redirectTarget(url: String, headers: Map<String, String>): String {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.instanceFollowRedirects = false
    conn.connectTimeout = 15000; conn.readTimeout = 30000
    headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
    CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
    try {
        val code = conn.responseCode
        if (code !in 300..399) error("HTTP $code from ${URL(url).host}")
        return URL(URL(url), conn.getHeaderField("Location") ?: error("HTTP $code without an address")).toString()
    } finally { conn.disconnect() }
}

/** Orca's extract_remote_filename (filename="…"), with RFC 5987's filename*=UTF-8''… first; path segments dropped. */
private fun fileName(disposition: String?, path: String): String {
    val star = disposition?.let { Regex("filename\\*=UTF-8''([^;]+)", RegexOption.IGNORE_CASE).find(it) }?.groupValues?.get(1)?.let(Uri::decode)
    val plain = disposition?.let { Regex("filename=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(it) }?.groupValues?.get(1)?.let(Uri::decode) // Printables percent-encodes it
    val name = File(star ?: plain ?: Uri.decode(path.substringAfterLast('/'))).name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim()
    return name.ifBlank { "model.stl" }
}

/**
 * The browser of the model sites' tab (Printables, Thingiverse), made once and kept while the app runs, so switching tabs keeps the page, its scroll
 * and the sign-in. Slicer links and file downloads go to [onFile] instead of the browser.
 */
class PrintablesBrowser(context: Context, private val onError: (String) -> Unit, private val onFile: (url: String, userAgent: String) -> Unit) {
    var loading by mutableFloatStateOf(0f) // page loading, 0..1
    var canGoBack by mutableStateOf(false)
    var host by mutableStateOf("") // of the page shown: which site's button is lit

    @SuppressLint("SetJavaScriptEnabled") // printables.com is a JavaScript app
    val view: WebView = WebView(context).apply {
        layoutParams = FILL // see DeviceTab
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true) // Prusa Account's sign-in sets cookies for printables.com
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                slicerLinkFile(url)?.let { onFile(it, settings.userAgentString); return true }
                // Other web pages (Prusa Account's sign-in among them) stay in the tab; other apps' links are not opened.
                return request.url.scheme?.lowercase() !in setOf("http", "https")
            }
            // Thingiverse's Download buttons load the file in a hidden frame (www.thingiverse.com/download:<id>, which
            // redirects to the file on cdn.thingiverse.com), whose download never reaches the download listener, and the
            // redirect's target is not shown to the app. So the frame's own request is made here, with the headers the
            // browser gave it and the tab's cookies, and the file's address taken from the redirect; the frame gets an
            // empty page.
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val u = request.url
                if (request.isForMainFrame || u.host != "www.thingiverse.com" || u.path?.startsWith("/download:") != true) return null
                val file = runCatching { redirectTarget(u.toString(), request.requestHeaders) }
                view.post { file.fold({ onFile(it, view.settings.userAgentString) }, { onError(it.message ?: "Download failed") }) }
                return WebResourceResponse("text/plain", "utf-8", java.io.ByteArrayInputStream(ByteArray(0)))
            }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                canGoBack = view.canGoBack()
                host = url?.let { Uri.parse(it).host }.orEmpty().lowercase()
            }
        }
        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) { loading = newProgress / 100f }
        }
        // The site's own Download buttons: a file response, not a page.
        setDownloadListener { url, userAgent, _, _, _ -> onFile(url, userAgent) }
        loadUrl(MODEL_SITES.first().second)
    }
}

/** The tab: the site with Back, Reload and a button per site (its home page), the loading bar and the download's progress. */
@Composable
fun PrintablesTab(browser: PrintablesBrowser, download: Float?, downloadName: String, onCancelDownload: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxSize()) { // opaque: covers the 3D view, which stays alive underneath
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                LineIconButton(LineIcons.ChevronLeft, "Back", enabled = browser.canGoBack) { browser.view.goBack() }
                TextButton(onClick = { browser.view.reload() }) { Text("Reload") }
                for ((name, home) in MODEL_SITES) {
                    val here = browser.host.endsWith(Uri.parse(home).host!!.removePrefix("www."))
                    TextButton(onClick = { browser.view.loadUrl(home) }) {
                        Text(name, color = if (here) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.weight(1f))
                if (download != null) {
                    Text(downloadName, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(2f, fill = false))
                    TextButton(onClick = onCancelDownload) { Text("Cancel") }
                }
            }
            when {
                download != null && download >= 0f -> LinearProgressIndicator(progress = { download }, Modifier.fillMaxWidth())
                download != null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                browser.loading < 1f -> LinearProgressIndicator(progress = { browser.loading }, Modifier.fillMaxWidth())
            }
            AndroidView(factory = { browser.view.also { (it.parent as? ViewGroup)?.removeView(it) } }, modifier = Modifier.weight(1f).fillMaxWidth())
        }
    }
}

/** Orca's FileArchiveDialog: the models in a downloaded ZIP, all ticked; the ticked ones are loaded. */
@Composable
fun ZipChooser(name: String, models: List<ZipModel>, onDismiss: () -> Unit, onLoad: (List<String>) -> Unit) {
    var picked by remember(models) { mutableStateOf(models.map { it.path }.toSet()) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(0.dp)) {
                items(models) { m ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(m.path in picked, onCheckedChange = { picked = if (it) picked + m.path else picked - m.path })
                        Text(m.path, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        Spacer(Modifier.width(8.dp))
                        Text(if (m.size >= 1 shl 20) "%.1f MB".format(m.size / 1048576.0) else "${(m.size + 1023) / 1024} KB",
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = picked.isNotEmpty(), onClick = { onLoad(models.map { it.path }.filter { it in picked }) }) { Text("Load") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
