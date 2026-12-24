package cam

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
  override fun onCreate(s: Bundle?) {
    super.onCreate(s)
    val askCam = registerForActivityResult(ActivityResultContracts.RequestPermission()) { recreate() }
    setContent {
      MaterialTheme {
        val ctx = LocalContext.current
        var granted by remember {
          mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
          )
        }
        if (!granted) {
          Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Button(onClick = { askCam.launch(Manifest.permission.CAMERA) }) { Text("Allow Camera") }
          }
        } else {
          BudgetCamApp()
        }
      }
    }
  }
}

@Composable
private fun BudgetCamApp() {
  val ctx = LocalContext.current
  val owner = LocalLifecycleOwner.current
  val io = remember { Executors.newSingleThreadExecutor() }

  var lens by remember { mutableStateOf(CameraSelector.DEFAULT_BACK_CAMERA) }
  var flash by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_AUTO) }
  var zoom by remember { mutableFloatStateOf(1f) }
  var ev by remember { mutableIntStateOf(0) }
  var rawLook by remember { mutableStateOf(true) }
  var saving by remember { mutableStateOf(false) }

  var cam by remember { mutableStateOf<Camera?>(null) }
  var cap by remember { mutableStateOf<ImageCapture?>(null) }
  var pv by remember { mutableStateOf<PreviewView?>(null) }
  var lastUri by remember { mutableStateOf<Uri?>(null) }
  var lastThumb by remember { mutableStateOf<Bitmap?>(null) }

  DisposableEffect(Unit) { onDispose { io.shutdown() } }

  LaunchedEffect(lens, flash, pv) {
    val view = pv ?: return@LaunchedEffect
    val fut = ProcessCameraProvider.getInstance(ctx)
    fut.addListener({
      try {
        val provider = fut.get()
        val prev = Preview.Builder().build().also { it.surfaceProvider = view.surfaceProvider }
        val capture = ImageCapture.Builder()
          .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
          .setFlashMode(flash)
          .build()
        provider.unbindAll()
        val bound = provider.bindToLifecycle(owner, lens, prev, capture)
        cam = bound
        cap = capture
        bound.cameraControl.setZoomRatio(zoom)
        val r = bound.cameraInfo.exposureState.exposureCompensationRange
        bound.cameraControl.setExposureCompensationIndex(ev.coerceIn(r.lower, r.upper))
      } catch (e: Exception) {
        Toast.makeText(ctx, e.message ?: "Camera error", Toast.LENGTH_SHORT).show()
      }
    }, ContextCompat.getMainExecutor(ctx))
  }

  Box(Modifier.fillMaxSize().background(Color.Black)) {
    AndroidView(
      modifier = Modifier.fillMaxSize().pointerInput(cam, pv) {
        detectTapGestures { pos ->
          val c = cam ?: return@detectTapGestures
          val v = pv ?: return@detectTapGestures
          val pt = v.meteringPointFactory.createPoint(pos.x, pos.y)
          c.cameraControl.startFocusAndMetering(FocusMeteringAction.Builder(pt).build())
        }
      },
      factory = { context ->
        PreviewView(context).apply {
          if (!rawLook) {
            val cm = ColorMatrix().apply { setSaturation(1.15f) }
            setLayerType(android.view.View.LAYER_TYPE_HARDWARE, android.graphics.Paint().apply {
              colorFilter = ColorMatrixColorFilter(cm)
            })
          }
          pv = this
        }
      },
      update = { view ->
        val paint = if (rawLook) null else android.graphics.Paint().apply {
          colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.15f) })
        }
        view.setLayerType(android.view.View.LAYER_TYPE_HARDWARE, paint)
      }
    )

    Row(
      Modifier.fillMaxWidth().align(Alignment.TopCenter).padding(12.dp),
      horizontalArrangement = Arrangement.SpaceBetween
    ) {
      Button(onClick = {
        flash = when (flash) {
          ImageCapture.FLASH_MODE_AUTO -> ImageCapture.FLASH_MODE_ON
          ImageCapture.FLASH_MODE_ON -> ImageCapture.FLASH_MODE_OFF
          else -> ImageCapture.FLASH_MODE_AUTO
        }
      }) {
        Text(when (flash) {
          ImageCapture.FLASH_MODE_ON -> "Flash ON"
          ImageCapture.FLASH_MODE_OFF -> "Flash OFF"
          else -> "Flash AUTO"
        })
      }
      Button(onClick = { rawLook = !rawLook }) { Text(if (rawLook) "Raw" else "Crisp") }
      Button(onClick = {
        lens = if (lens == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA
        else CameraSelector.DEFAULT_BACK_CAMERA
      }) { Text("Flip") }
    }

    Column(
      Modifier.fillMaxWidth().align(Alignment.BottomCenter).background(Color(0x99000000)).padding(14.dp),
      horizontalAlignment = Alignment.CenterHorizontally
    ) {
      Text("Zoom ${"%.1f".format(zoom)}x  |  EV $ev", color = Color.White)
      Slider(value = zoom, onValueChange = { zoom = it; cam?.cameraControl?.setZoomRatio(it) }, valueRange = 1f..4f)
      Slider(
        value = ev.toFloat(),
        onValueChange = { ev = it.toInt(); cam?.cameraControl?.setExposureCompensationIndex(ev) },
        valueRange = -4f..4f
      )
      Spacer(Modifier.height(6.dp))
      Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
      ) {
        Box(
          Modifier.size(52.dp).clip(RoundedCornerShape(8.dp)).border(1.dp, Color.White, RoundedCornerShape(8.dp))
            .clickable {
              lastUri?.let { uri ->
                ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
              }
            },
          contentAlignment = Alignment.Center
        ) {
          lastThumb?.let { Image(it.asImageBitmap(), null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
            ?: Text("IMG", color = Color.White)
        }

        Button(
          enabled = !saving,
          shape = CircleShape,
          modifier = Modifier.size(72.dp),
          onClick = {
            val c = cap ?: return@Button
            saving = true
            val vals = ContentValues().apply {
              put(MediaStore.MediaColumns.DISPLAY_NAME, "BudgetCam_${System.currentTimeMillis()}")
              put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
              put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/BudgetCam")
            }
            val opts = ImageCapture.OutputFileOptions.Builder(
              ctx.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, vals
            ).build()
            c.takePicture(opts, io, object : ImageCapture.OnImageSavedCallback {
              override fun onImageSaved(res: ImageCapture.OutputFileResults) {
                val uri = res.savedUri
                val bmp = uri?.let { u ->
                  ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it) }
                    ?.let { Bitmap.createScaledBitmap(it, 128, 128, true) }
                }
                ContextCompat.getMainExecutor(ctx).execute {
                  saving = false
                  lastUri = uri
                  lastThumb = bmp
                  Toast.makeText(ctx, "Saved", Toast.LENGTH_SHORT).show()
                }
              }
              override fun onError(e: ImageCaptureException) {
                ContextCompat.getMainExecutor(ctx).execute {
                  saving = false
                  Toast.makeText(ctx, e.message ?: "Failed", Toast.LENGTH_SHORT).show()
                }
              }
            })
          }
        ) { Text(if (saving) "..." else "SNAP") }

        Spacer(Modifier.size(52.dp))
      }
    }
  }
}
