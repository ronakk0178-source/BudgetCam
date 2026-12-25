package cam

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.util.Size
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val prefs = getSharedPreferences("crash", MODE_PRIVATE)
    val old = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
      prefs.edit().putString("log", e.stackTraceToString()).commit()
      old?.uncaughtException(t, e)
    }
    setContent {
      MaterialTheme(darkColorScheme()) {
        var log by remember { mutableStateOf(prefs.getString("log", null)) }
        var granted by remember { mutableStateOf(hasCamera()) }
        val ask = rememberLauncherForActivityResult(
          ActivityResultContracts.RequestPermission()
        ) { granted = it }
        val crash = log
        if (crash != null) {
          Column(
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
          ) {
            Button({ prefs.edit().clear().apply(); log = null }) { Text("Clear and retry") }
            Text(crash, color = Color.White)
          }
        } else if (granted) {
          CameraScreen(this)
        } else {
          Box(Modifier.fillMaxSize(), Alignment.Center) {
            Button({ ask.launch(Manifest.permission.CAMERA) }) { Text("Allow camera") }
          }
        }
      }
    }
  }

  private fun hasCamera() =
    ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == 0
}

@Composable
fun CameraScreen(activity: ComponentActivity) {
  val main = remember { ContextCompat.getMainExecutor(activity) }
  val view = remember {
    PreviewView(activity).apply {
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
    }
  }
  val capture = remember { ImageCapture.Builder().build() }
  var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
  var camera by remember { mutableStateOf<Camera?>(null) }
  var front by remember { mutableStateOf(false) }
  var flash by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_AUTO) }
  var zoom by remember { mutableFloatStateOf(1f) }
  var ev by remember { mutableFloatStateOf(0f) }
  var busy by remember { mutableStateOf(false) }
  var msg by remember { mutableStateOf("") }
  var thumb by remember { mutableStateOf<Bitmap?>(null) }
  var last by remember { mutableStateOf<Uri?>(null) }

  LaunchedEffect(Unit) {
    val future = ProcessCameraProvider.getInstance(activity)
    future.addListener({
      try {
        provider = future.get()
      } catch (e: Exception) {
        msg = "Camera error: ${e.message}"
      }
    }, main)
  }

  LaunchedEffect(provider, front) {
    val p = provider ?: return@LaunchedEffect
    try {
      p.unbindAll()
      val preview = Preview.Builder().build()
      preview.setSurfaceProvider(view.surfaceProvider)
      val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA
      else CameraSelector.DEFAULT_BACK_CAMERA
      camera = p.bindToLifecycle(activity, selector, preview, capture)
      zoom = 1f
      ev = 0f
      camera?.cameraControl?.setZoomRatio(1f)
      camera?.cameraControl?.setExposureCompensationIndex(0)
      msg = ""
    } catch (e: Exception) {
      camera = null
      msg = "Camera error: ${e.message}"
    }
  }

  DisposableEffect(camera) {
    view.setOnTouchListener { v, event ->
      if (event.action == MotionEvent.ACTION_UP) {
        val point = view.meteringPointFactory.createPoint(event.x, event.y)
        camera?.cameraControl?.startFocusAndMetering(FocusMeteringAction.Builder(point).build())
        v.performClick()
      }
      true
    }
    onDispose { view.setOnTouchListener(null) }
  }

  fun snap() {
    busy = true
    capture.flashMode = flash
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_${System.currentTimeMillis()}.jpg")
      put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
      put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BudgetCam")
    }
    val options = ImageCapture.OutputFileOptions.Builder(
      activity.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
    ).build()
    capture.takePicture(options, main, object : ImageCapture.OnImageSavedCallback {
      override fun onImageSaved(result: ImageCapture.OutputFileResults) {
        busy = false
        msg = "Saved"
        val uri = result.savedUri ?: return
        last = uri
        thread {
          val small = runCatching {
            activity.contentResolver.loadThumbnail(uri, Size(160, 160), null)
          }.getOrNull()
          main.execute { thumb = small }
        }
      }

      override fun onError(e: ImageCaptureException) {
        busy = false
        msg = "Capture failed: ${e.message}"
      }
    })
  }

  Box(Modifier.fillMaxSize().background(Color.Black)) {
    AndroidView({ view }, Modifier.fillMaxSize())
    Column(
      Modifier.align(Alignment.BottomCenter)
        .background(Color(0x99000000))
        .navigationBarsPadding()
        .padding(12.dp)
    ) {
      Text(msg, color = Color.White)
      camera?.let { cam ->
        val z = cam.cameraInfo.zoomState.value
        Text("Zoom %.1fx".format(zoom), color = Color.White)
        Slider(
          zoom,
          { zoom = it; cam.cameraControl.setZoomRatio(it) },
          valueRange = (z?.minZoomRatio ?: 1f)..(z?.maxZoomRatio ?: 1f)
        )
        val exposure = cam.cameraInfo.exposureState
        if (exposure.isExposureCompensationSupported) {
          val r = exposure.exposureCompensationRange
          Text(
            "EV %.1f".format(ev.toInt() * exposure.exposureCompensationStep.toFloat()),
            color = Color.White
          )
          Slider(
            ev,
            { ev = it; cam.cameraControl.setExposureCompensationIndex(it.toInt()) },
            valueRange = r.lower.toFloat()..r.upper.toFloat()
          )
        }
      }
      Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        Box(Modifier.size(56.dp).background(Color.DarkGray).clickable {
          last?.let {
            runCatching {
              activity.startActivity(
                Intent(Intent.ACTION_VIEW)
                  .setDataAndType(it, "image/jpeg")
                  .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
              )
            }
          }
        }) {
          thumb?.let { Image(it.asImageBitmap(), "Last photo", Modifier.fillMaxSize()) }
        }
        val label = when (flash) {
          ImageCapture.FLASH_MODE_AUTO -> "AUTO"
          ImageCapture.FLASH_MODE_ON -> "ON"
          else -> "OFF"
        }
        TextButton(
          { flash = (flash + 1) % 3 },
          enabled = camera?.cameraInfo?.hasFlashUnit() == true
        ) { Text("⚡$label") }
        Button({ snap() }, enabled = camera != null && !busy) { Text("SNAP") }
        TextButton(
          { camera = null; front = !front },
          enabled = !busy && provider?.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) == true
        ) { Text("FLIP") }
      }
    }
  }
}
