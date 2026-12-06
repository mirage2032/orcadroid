package app.orcadroid

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Native.init(filesDir.absolutePath, cacheDir.absolutePath)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize()) { SliceScreen() } } }
    }

    @androidx.compose.runtime.Composable
    private fun SliceScreen() {
        var status by remember { mutableStateOf("Open an STL, OBJ or 3MF file.") }
        var busy by remember { mutableStateOf(false) }
        val scope = rememberCoroutineScope()

        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri == null) return@rememberLauncherForActivityResult
            busy = true
            status = "Slicing…"
            scope.launch {
                status = withContext(Dispatchers.Default) {
                    runCatching {
                        val model = copyToCache(uri)
                        val objects = Native.loadModel(model.path)
                        val gcode = File(cacheDir, model.nameWithoutExtension + ".gcode")
                        val stats = Native.slice(gcode.path)
                        "${model.name}: $objects object(s)\n$stats\n${gcode.length()} bytes → ${gcode.path}"
                    }.getOrElse { "Failed: ${it.message}" }
                }
                busy = false
            }
        }

        Column(Modifier.safeDrawingPadding().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Button(enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text("Open model") }
            Text(status)
        }
    }

    /** libslic3r needs a real path with the original extension: copy the picked document into the cache. */
    private fun copyToCache(uri: Uri): File {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "model.stl"
        val file = File(cacheDir, File(name).name) // File(name).name drops any path in a hostile display name
        contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }
}
