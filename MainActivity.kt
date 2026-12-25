package cam

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Size
import android.view.View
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
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import java.util.concurrent.TimeUnit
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
            Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp)
          ) {
            Button({ prefs.edit().clear().apply(); log = null }) { Text("Clear and retry") }
            Spacer(Modifier.height(12.dp))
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
  val handler = remember { Handler(Looper.getMainLooper()) }
  val previewView = remember {
    PreviewView(activity).apply {
      implementationMode = PreviewView.ImplementationMode.COMPATIBLE
      scaleType = PreviewView.ScaleType.FILL_CENTER
    }
  }
  val capture = remember {
    ImageCapture.Builder()
      .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
      .build()
  }

  var provider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
  var camera by remember { mutableStateOf<Camera?>(null) }
  var front by remember { mutableStateOf(false) }
  var flash by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_AUTO) }
  var zoom by remember { mutableFloatStateOf(1f) }
  var ev by remember { mutableFloatStateOf(0f) }
  var crisp by remember { mutableStateOf(false) }
  var busy by remember { mutableStateOf(false) }
  var msg by remember { mutableStateOf("") }
  var focusPoint by remember { mutableStateOf<Offset?>(null) }
  var thumb by remember { mutableStateOf<Bitmap?>(null) }
  var lastUri by remember { mutableStateOf<Uri?>(null) }

  fun loadLatestBudgetCamPhoto() {
    thread {
      val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
      val projection = arrayOf(MediaStore.Images.Media._ID)
      val selection = "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ?"
      val args = arrayOf("%Pictures/BudgetCam%")
      activity.contentResolver.query(
        collection,
        projection,
        selection,
        args,
        "${MediaStore.Images.Media.DATE_ADDED} DESC"
      )?.use { cursor ->
        if (cursor.moveToFirst()) {
          val id = cursor.getLong(0)
          val uri = ContentUris.withAppendedId(collection, id)
          val bmp = runCatching {
            activity.contentResolver.loadThumbnail(uri, Size(160, 160), null)
          }.getOrNull()
          main.execute {
            lastUri = uri
            thumb = bmp
          }
        }
      }
    }
  }

  LaunchedEffect(Unit) {
    loadLatestBudgetCamPhoto()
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
      val preview = Preview.Builder().build().also {
        it.setSurfaceProvider(previewView.surfaceProvider)
      }
      val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA
      else CameraSelector.DEFAULT_BACK_CAMERA
      val bound = p.bindToLifecycle(activity, selector, preview, capture)
      camera = bound
      val minZ = bound.cameraInfo.zoomState.value?.minZoomRatio ?: 1f
      zoom = 1f.coerceAtLeast(minZ)
      ev = 0f
      bound.cameraControl.setZoomRatio(zoom)
      bound.cameraControl.setExposureCompensationIndex(0)
      msg = ""
    } catch (e: Exception) {
      camera = null
      msg = "Camera error: ${e.message}"
    }
  }

  DisposableEffect(focusPoint) {
    val runnable = Runnable { focusPoint = null }
    if (focusPoint != null) handler.postDelayed(runnable, 1200)
    onDispose { handler.removeCallbacks(runnable) }
  }

  fun applyZoom(target: Float) {
    val cam = camera ?: return
    val z = cam.cameraInfo.zoomState.value
    val minZ = z?.minZoomRatio ?: 1f
    val maxZ = z?.maxZoomRatio ?: 8f
    val clamped = target.coerceIn(minZ, maxZ)
    zoom = clamped
    cam.cameraControl.setZoomRatio(clamped)
  }

  fun snap() {
    if (busy || camera == null) return
    busy = true
    capture.flashMode = flash
    val name = "BudgetCam_${System.currentTimeMillis()}"
    val values = ContentValues().apply {
      put(MediaStore.MediaColumns.DISPLAY_NAME, "$name.jpg")
      put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
      put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BudgetCam")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        put(MediaStore.Images.Media.IS_PENDING, 1)
      }
    }
    val options = ImageCapture.OutputFileOptions.Builder(
      activity.contentResolver,
      MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
      values
    ).build()

    capture.takePicture(options, main, object : ImageCapture.OnImageSavedCallback {
      override fun onImageSaved(result: ImageCapture.OutputFileResults) {
        val uri = result.savedUri
        if (uri != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
          runCatching { activity.contentResolver.update(uri, done, null, null) }
        }
        busy = false
        msg = "Saved to Pictures/BudgetCam"
        lastUri = uri
        if (uri != null) {
          thread {
            val small = runCatching {
              activity.contentResolver.loadThumbnail(uri, Size(160, 160), null)
            }.getOrNull()
            main.execute { thumb = small }
          }
        }
      }

      override fun onError(e: ImageCaptureException) {
        busy = false
        msg = "Capture failed: ${e.message}"
      }
    })
  }

  Box(Modifier.fillMaxSize().background(Color.Black)) {
    AndroidView(
      factory = { previewView },
      update = { view ->
        val paint = if (!crisp) null else Paint().apply {
          colorFilter = ColorMatrixColorFilter(
            ColorMatrix().apply { setSaturation(1.12f) }
          )
        }
        view.setLayerType(View.LAYER_TYPE_HARDWARE, paint)
      },
      modifier = Modifier
        .fillMaxSize()
        .pointerInput(camera) {
          detectTapGestures { offset ->
            focusPoint = offset
            val cam = camera ?: return@detectTapGestures
            val point = previewView.meteringPointFactory.createPoint(offset.x, offset.y)
            val action = FocusMeteringAction.Builder(point)
              .setAutoCancelDuration(3, TimeUnit.SECONDS)
              .build()
            cam.cameraControl.startFocusAndMetering(action)
          }
        }
        .pointerInput(camera) {
          detectTransformGestures { _, _, zoomChange, _ ->
            if (zoomChange != 1f) applyZoom(zoom * zoomChange)
          }
        }
    )

    focusPoint?.let { pt ->
      val density = activity.resources.displayMetrics.density
      Box(
        Modifier
          .offset(x = (pt.x / density).dp - 32.dp, y = (pt.y / density).dp - 32.dp)
          .size(64.dp)
          .border(2.dp, Color(0xFFFFD54F), CircleShape)
      )
    }

    Row(
      Modifier
        .fillMaxWidth()
        .align(Alignment.TopCenter)
        .safeDrawingPadding()
        .padding(horizontal = 12.dp, vertical = 8.dp),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically
    ) {
      val flashLabel = when (flash) {
        ImageCapture.FLASH_MODE_AUTO -> "AUTO"
        ImageCapture.FLASH_MODE_ON -> "ON"
        else -> "OFF"
      }
      Box(
        Modifier
          .clip(RoundedCornerShape(20.dp))
          .background(Color(0x99000000))
          .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
      ) {
        TextButton(
          onClick = { flash = (flash + 1) % 3 },
          enabled = camera?.cameraInfo?.hasFlashUnit() == true
        ) { Text("⚡ $flashLabel", color = Color.White) }
      }

      Box(
        Modifier
          .clip(RoundedCornerShape(20.dp))
          .background(Color(0x99000000))
          .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
      ) {
        TextButton(onClick = { crisp = !crisp }) {
          Text(if (crisp) "Crisp" else "Natural", color = Color.White)
        }
      }

      Box(
        Modifier
          .clip(RoundedCornerShape(20.dp))
          .background(Color(0x99000000))
          .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(20.dp))
      ) {
        TextButton(
          onClick = {
            camera = null
            front = !front
          },
          enabled = !busy && provider?.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) == true
        ) { Text("FLIP", color = Color.White) }
      }
    }

    Column(
      Modifier
        .align(Alignment.BottomCenter)
        .fillMaxWidth()
        .background(Color(0xB3000000))
        .navigationBarsPadding()
        .padding(horizontal = 16.dp, vertical = 12.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      if (msg.isNotEmpty()) {
        Text(msg, color = Color(0xFFFFD54F), modifier = Modifier.padding(bottom = 4.dp))
      }

      camera?.let { cam ->
        val z = cam.cameraInfo.zoomState.value
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
          Text("Zoom ${"%.1f".format(zoom)}x", color = Color.White)
          if (zoom != 1f) {
            Text(
              "1x",
              color = Color(0xFF90CAF9),
              modifier = Modifier.clickable { applyZoom(1f) }
            )
          }
        }
        Slider(
          value = zoom,
          onValueChange = { applyZoom(it) },
          valueRange = (z?.minZoomRatio ?: 1f)..(z?.maxZoomRatio ?: 1f)
        )

        val exposure = cam.cameraInfo.exposureState
        if (exposure.isExposureCompensationSupported) {
          val r = exposure.exposureCompensationRange
          Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
            Text(
              "EV ${"%+.1f".format(ev.toInt() * exposure.exposureCompensationStep.toFloat())}",
              color = Color.White
            )
            if (ev != 0f) {
              Text(
                "Reset",
                color = Color(0xFF90CAF9),
                modifier = Modifier.clickable {
                  ev = 0f
                  cam.cameraControl.setExposureCompensationIndex(0)
                }
              )
            }
          }
          Slider(
            value = ev,
            onValueChange = {
              ev = it
              cam.cameraControl.setExposureCompensationIndex(it.toInt())
            },
            valueRange = r.lower.toFloat()..r.upper.toFloat()
          )
        }
      }

      Spacer(Modifier.height(6.dp))

      Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Box(
          Modifier
            .size(58.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Color.DarkGray)
            .border(1.dp, Color.White.copy(alpha = 0.35f), RoundedCornerShape(10.dp))
            .clickable {
              lastUri?.let { uri ->
                runCatching {
                  activity.startActivity(
                    Intent(Intent.ACTION_VIEW)
                      .setDataAndType(uri, "image/jpeg")
                      .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                  )
                }
              }
            },
          contentAlignment = Alignment.Center
        ) {
          thumb?.let {
            Image(
              it.asImageBitmap(),
              contentDescription = "Last photo",
              contentScale = ContentScale.Crop,
              modifier = Modifier.fillMaxSize()
            )
          } ?: Text("IMG", color = Color.White)
        }

        Button(
          onClick = { snap() },
          enabled = camera != null && !busy,
          shape = CircleShape,
          modifier = Modifier.size(76.dp)
        ) {
          Text(if (busy) "..." else "SNAP")
        }

        Spacer(Modifier.size(58.dp))
      }
    }
  }
}
