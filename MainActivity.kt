package cam

import android.Manifest.permission.CAMERA
import android.Manifest.permission.RECORD_AUDIO
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts as A
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import kotlin.math.ln
import kotlin.math.exp

class MainActivity : ComponentActivity() {
    private var engine: CameraEngine? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { MaterialTheme(darkColorScheme()) {
            var granted by remember { mutableStateOf(has(CAMERA)) }
            val ask = rememberLauncherForActivityResult(A.RequestMultiplePermissions()) { granted = has(CAMERA) }
            LaunchedEffect(Unit) { if (!granted || !has(RECORD_AUDIO)) ask.launch(arrayOf(CAMERA, RECORD_AUDIO)) }
            if (!granted) Button({ ask.launch(arrayOf(CAMERA)) }) { Text("Allow camera") }
            else {
                val e = remember { runCatching { CameraEngine(this, detectCaps(this)).also { engine = it } }.getOrNull() }
                if (e == null) Text("No usable back camera") else Hud(e) { has(RECORD_AUDIO) }
            }
        } }
    }
    private fun has(p: String) = ContextCompat.checkSelfPermission(this, p) == 0
    override fun onDestroy() { engine?.release(); super.onDestroy() }
}

@Composable
fun Hud(e: CameraEngine, mic: () -> Boolean) {
    val c = e.caps
    val ctx = LocalContext.current
    val owner = ctx as ComponentActivity
    var manual by remember { mutableStateOf(false) }
    var iso by remember { mutableFloatStateOf(c.iso?.lower?.toFloat() ?: 100f) }
    var shutter by remember { mutableFloatStateOf(ln(20_000_000f)) }
    var fps by remember { mutableStateOf<Int?>(null) }
    var flat by remember { mutableStateOf(Look.flat) }
    var zebra by remember { mutableStateOf(Look.zebra) }
    var peak by remember { mutableStateOf(Look.peaking) }
    var lut by remember { mutableStateOf(Look.lut) }
    val teal = remember { tealOrange() }
    val pick = rememberLauncherForActivityResult(A.OpenDocument()) { uri ->
        if (uri != null) try {
            ctx.contentResolver.openInputStream(uri)!!.bufferedReader().useLines { lut = parseCube("Imported", it); Look.lut = lut }
        } catch (x: Exception) { e.status = "Invalid .cube: ${x.message}" }
    }
    fun apply() = e.controls(manual, iso.toInt(), exp(shutter).toLong(), fps)

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView({ PreviewView(it).also { v -> v.implementationMode = PreviewView.ImplementationMode.COMPATIBLE; e.start(owner, v) } }, Modifier.fillMaxSize())
        Column(Modifier.align(Alignment.TopStart).padding(12.dp)) {
            Text(e.status, color = Color.White)
            Canvas(Modifier.size(128.dp, 48.dp).background(Color(0x88000000))) {
                val w = size.width / 32
                e.histogram.forEachIndexed { i, v -> drawRect(Color.White, Offset(i * w, size.height * (1 - v)), Size(w, size.height * v)) }
            }
            LinearProgressIndicator({ e.audio.coerceIn(0f, 1f) }, Modifier.width(128.dp))
        }
        Column(Modifier.align(Alignment.BottomCenter).background(Color(0x88000000)).padding(8.dp)) {
            if (manual) {
                Text("ISO ${iso.toInt()}", color = Color.White)
                Slider(iso, { iso = it; apply() }, valueRange = c.iso!!.lower.toFloat()..c.iso.upper.toFloat())
                Text("Shutter 1/${(1e9 / exp(shutter)).toInt()} s", color = Color.White)
                val lo = c.exposureNs!!.lower.toFloat()
                val hi = minOf(c.exposureNs.upper, 1_000_000_000L / (fps ?: 30)).toFloat()
                Slider(shutter, { shutter = it; apply() }, valueRange = ln(lo)..ln(hi))
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(6.dp)) {
                @Composable fun chip(t: String, on: Boolean, enabled: Boolean = true, click: () -> Unit) =
                    FilterChip(on, click, { Text(t) }, enabled = enabled)
                chip("Manual", manual, c.manual) { manual = !manual; apply() }
                for (f in listOf(24, 30, 60)) chip("${f}fps", fps == f, f in c.fps) { fps = if (fps == f) null else f; apply() }
                chip("Flat", flat) { flat = !flat; Look.flat = flat }
                chip("Zebra", zebra) { zebra = !zebra; Look.zebra = zebra }
                chip("Peaking", peak) { peak = !peak; Look.peaking = peak }
                chip("No LUT", lut == null) { lut = null; Look.lut = null }
                chip("Teal/Orange", lut === teal) { lut = teal; Look.lut = teal }
                chip(".cube…", lut?.name == "Imported") { pick.launch(arrayOf("*/*")) }
                Button({ e.toggleRecord(mic()) }, enabled = !e.busy) { Text(if (e.recording) "Stop" else "Record") }
                Button({ e.burst(manual) }, enabled = !e.busy && !e.recording) { Text("HDR") }
            }
        }
    }
}
