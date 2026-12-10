package app.orcadroid

import android.annotation.SuppressLint
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.net.URI

/** Web page of the printer (Mainsail/Fluidd on the Moonraker host, port 80), as Orca's Device tab shows it. */
fun deviceUrl(moonrakerUrl: String): String? = runCatching {
    val u = moonrakerUrl.trim().let { if ("://" in it) it else "http://$it" }
    URI(u).host?.let { "http://$it/" }
}.getOrNull()

/** The printer preset's own web page address (Orca's print_host_webui), with http:// when it has no scheme. */
fun deviceWebUi(url: String): String = url.trim().let { if ("://" in it) it else "http://$it" }

/**
 * A WebView's layout size. Left at the default (wrap content), Chromium lays the page out for its content's height:
 * 100vh and height media queries read 0, so pages that size a dialog by the screen show it empty (Printables' cookie
 * question: invisible, its dimmed backdrop catching every tap).
 */
val FILL = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)

@SuppressLint("SetJavaScriptEnabled") // Mainsail and Fluidd are JavaScript apps; the page is the user's own printer
@Composable
fun DeviceTab(url: String?, onSetup: () -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier.fillMaxSize()) { // opaque: covers the 3D view, which stays alive underneath
        if (url == null) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.Start) {
                Text("This printer has no connection yet.", style = MaterialTheme.typography.titleMedium)
                Button(onClick = onSetup) { Text("Set up Klipper connection") }
            }
        } else Box(Modifier.fillMaxSize()) {
            AndroidView(factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = FILL
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // Camera streams play as in a desktop browser: a video that is not muted (a WebRTC or HLS camera) starts
                    // by itself instead of waiting on a tap behind a grey play button, and an http camera on an https
                    // dashboard loads as Chrome's mixed-content upgrade lets it.
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    webViewClient = WebViewClient() // stay inside the tab instead of opening a browser
                    // The dashboard's console in logcat (tag DeviceWeb): why a camera stays blank on a given printer.
                    webChromeClient = object : android.webkit.WebChromeClient() {
                        override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                            android.util.Log.i("DeviceWeb", "${m.messageLevel()} ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                            return true
                        }
                    }
                    loadUrl(url)
                }
            }, update = { if (it.url?.startsWith(url) != true) it.loadUrl(url) }, modifier = Modifier.fillMaxSize())
            // The address can change without slicing first (Send > Connection needs a sliced plate).
            FilledTonalButton(onClick = onSetup, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)) { Text("Connection") }
        }
    }
}
