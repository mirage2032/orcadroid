package app.orcadroid

import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.PI

class MainActivity : ComponentActivity() {
    private lateinit var view: ModelView
    private lateinit var scene: Scene

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Native.init(filesDir.absolutePath, cacheDir.absolutePath)
        val renderer = ModelRenderer()
        scene = Scene(renderer) { if (::view.isInitialized) view.requestRender() }
        view = ModelView(this, scene)
        setContent { MaterialTheme { PrepareScreen() } }
        // Debug builds only: `am start --es model <path in app storage>` loads a model without the picker (for adb testing).
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        intent.getStringExtra("model")?.takeIf { debuggable }?.let { path -> load { File(path) } }
    }

    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { view.onPause(); super.onPause() }

    private var status by mutableStateOf("Open an STL, OBJ or 3MF file.")
    private var busy by mutableStateOf(false)

    private fun load(file: () -> File) {
        busy = true
        status = "Loading…"
        lifecycleScope.launch {
            status = withContext(Dispatchers.Default) {
                runCatching {
                    val model = file()
                    "${model.name}: ${Native.loadModel(model.path)} object(s)"
                }.getOrElse { "Failed: ${it.message}" }
            }
            scene.reload()
            busy = false
        }
    }

    private fun slice() {
        busy = true
        status = "Slicing…"
        lifecycleScope.launch {
            status = withContext(Dispatchers.Default) {
                runCatching {
                    val gcode = File(cacheDir, "plate.gcode")
                    "Sliced: ${Native.slice(gcode.path)}, ${gcode.length() / 1024} KB"
                }.getOrElse { "Failed: ${it.message}" }
            }
            busy = false
        }
    }

    @Composable
    private fun PrepareScreen() {
        val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) load { copyToCache(uri) }
        }

        Box(Modifier.fillMaxSize()) {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
            Column(Modifier.safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy, onClick = { picker.launch(arrayOf("*/*")) }) { Text("Open") }
                    Button(enabled = !busy && scene.objectCount > 0, onClick = ::slice) { Text("Slice") }
                }
                Text(status, style = MaterialTheme.typography.bodyMedium)
            }
            scene.pose?.let { pose ->
                ObjectPanel(pose, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp))
            }
        }
    }

    /** Exact values and actions for the selected object (Orca's gizmo fields + right-click menu). */
    @Composable
    private fun ObjectPanel(pose: Pose, modifier: Modifier) {
        val deg = (180 / PI).toFloat()
        Card(modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("X mm", pose.x, Modifier.weight(1f)) { scene.applyPose(pose.copy(x = it)) }
                    NumField("Y mm", pose.y, Modifier.weight(1f)) { scene.applyPose(pose.copy(y = it)) }
                    NumField("Rot Z°", pose.rz * deg, Modifier.weight(1f)) { scene.applyPose(pose.copy(rz = it / deg)) }
                    NumField("Scale %", pose.scale * 100, Modifier.weight(1f)) {
                        if (it > 0f) scene.applyPose(pose.copy(scale = it / 100))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val quarter = (PI / 2).toFloat()
                    OutlinedButton(onClick = { scene.applyPose(pose.copy(rx = pose.rx + quarter)) }) { Text("X+90°") }
                    OutlinedButton(onClick = { scene.applyPose(pose.copy(ry = pose.ry + quarter)) }) { Text("Y+90°") }
                    OutlinedButton(onClick = { scene.duplicateSelected() }) { Text("Copy") }
                    OutlinedButton(onClick = { scene.deleteSelected() }) { Text("Delete") }
                }
            }
        }
    }

    /** Number field that commits on the keyboard's Done action; shows the live value otherwise. */
    @Composable
    private fun NumField(label: String, value: Float, modifier: Modifier, onCommit: (Float) -> Unit) {
        val shown = String.format(Locale.US, "%.1f", value)
        var text by remember(shown) { mutableStateOf(shown) }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(label) },
            singleLine = true,
            modifier = modifier,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { text.replace(',', '.').toFloatOrNull()?.let(onCommit) }),
        )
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
