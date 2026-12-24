package cam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.hardware.camera2.CaptureRequest as R
import android.provider.MediaStore
import android.util.Range
import androidx.camera.camera2.interop.*
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.compose.runtime.*
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.File
import kotlin.concurrent.thread

@androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
class CameraEngine(private val ctx: Context, val caps: Caps) {
    var histogram by mutableStateOf(FloatArray(32)); private set
    var audio by mutableFloatStateOf(0f); private set
    var recording by mutableStateOf(false); private set
    var busy by mutableStateOf(false); private set
    var status by mutableStateOf("${caps.level} · RAW ${caps.raw} · 10-bit ${caps.tenBit}")

    private val main = ContextCompat.getMainExecutor(ctx)
    private val prevGl = GlProcessor(true) { h -> main.execute { histogram = h } }
    private val videoGl = GlProcessor(false)
    private var camera: Camera? = null
    private var provider: ProcessCameraProvider? = null
    private var active: Recording? = null
    private val still = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
    private val video = VideoCapture.withOutput(Recorder.Builder()
        .setQualitySelector(QualitySelector.from(if (caps.lowRam) Quality.HD else Quality.FHD,
            FallbackStrategy.lowerQualityOrHigherThan(Quality.HD)))
        .setTargetVideoEncodingBitRate(if (caps.lowRam) 12_000_000 else 20_000_000).build())

    fun start(owner: LifecycleOwner, view: PreviewView) {
        val f = ProcessCameraProvider.getInstance(ctx)
        f.addListener({
            try {
                val p = f.get(); provider = p; p.unbindAll()
                val preview = Preview.Builder().build().also { it.setSurfaceProvider(view.surfaceProvider) }
                val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(video).addUseCase(still)
                    .addEffect(GlEffect(CameraEffect.PREVIEW, prevGl))
                    .addEffect(GlEffect(CameraEffect.VIDEO_CAPTURE, videoGl)).build()
                camera = p.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, group)
            } catch (e: Exception) { status = "Camera unsupported: ${e.message}" }
        }, main)
    }

    /** fps null = auto. Manual values are ignored unless the hardware reports MANUAL_SENSOR. */
    fun controls(manual: Boolean, iso: Int, shutterNs: Long, fps: Int?) {
        val cam = camera ?: return
        val o = CaptureRequestOptions.Builder()
        val f = fps?.takeIf { it in caps.fps }
        if (f != null) o.setCaptureRequestOption(R.CONTROL_AE_TARGET_FPS_RANGE, Range(f, f))
        if (manual && caps.manual) {
            val frame = 1_000_000_000L / (f ?: 30)
            o.setCaptureRequestOption(R.CONTROL_AE_MODE, R.CONTROL_AE_MODE_OFF)
            o.setCaptureRequestOption(R.SENSOR_SENSITIVITY, caps.iso!!.clamp(iso))
            o.setCaptureRequestOption(R.SENSOR_EXPOSURE_TIME, caps.exposureNs!!.clamp(minOf(shutterNs, frame)))
            o.setCaptureRequestOption(R.SENSOR_FRAME_DURATION, frame)
        }
        Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(o.build())
    }

    @SuppressLint("MissingPermission")
    fun toggleRecord(withAudio: Boolean) {
        active?.let { it.stop(); active = null; return }
        if (recording || busy || camera == null) return
        val room = freeBytes() - 500_000_000L
        if (room < 100_000_000L) { status = "Storage too low"; return }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_${System.currentTimeMillis()}")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/BudgetCam")
        }
        val out = MediaStoreOutputOptions.Builder(ctx.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            .setContentValues(values).setFileSizeLimit(room).build()
        var p = video.output.prepareRecording(ctx, out)
        if (withAudio) p = p.withAudioEnabled()
        recording = true
        active = p.start(main) { e ->
            if (e is VideoRecordEvent.Status) audio = e.recordingStats.audioStats.audioAmplitude.toFloat()
            if (e is VideoRecordEvent.Finalize) {
                recording = false; active = null; audio = 0f
                status = if (e.hasError()) "Recording ended (code ${e.error})" else "Video saved"
            }
        }
    }

    fun burst(manual: Boolean) {
        val cam = camera ?: return
        if (busy || recording) return
        if (freeBytes() < 300_000_000L) { status = "Storage too low"; return }
        busy = true; status = "Hold still…"
        val ex = cam.cameraInfo.exposureState
        val n = caps.burst
        val files = mutableListOf<File>()
        fun done(msg: String) {
            files.forEach { it.delete() }
            if (ex.isExposureCompensationSupported) cam.cameraControl.setExposureCompensationIndex(0)
            status = msg; busy = false
        }
        fun exposed(j: Int, then: () -> Unit) {
            if (manual || !ex.isExposureCompensationSupported) { then(); return }
            val ev = ((j - n / 2) / ex.exposureCompensationStep.toFloat()).toInt()
            cam.cameraControl.setExposureCompensationIndex(ex.exposureCompensationRange.clamp(ev))
                .addListener({ then() }, main)
        }
        fun shoot(i: Int) {
            val file = File(ctx.cacheDir, "burst$i.jpg")
            files.add(file)
            still.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), main,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onError(e: ImageCaptureException) = done("Capture failed")
                    override fun onImageSaved(r: ImageCapture.OutputFileResults) {
                        if (i + 1 < n) { exposed(i + 1) { shoot(i + 1) }; return }
                        status = "Merging…"
                        thread {
                            val msg = try { Hdr.merge(ctx, files, caps.lowRam); "HDR saved" }
                                catch (e: OutOfMemoryError) { "Not enough memory" }
                                catch (e: Exception) { "Merge failed: ${e.message}" }
                            main.execute { done(msg) }
                        }
                    }
                })
        }
        exposed(0) { shoot(0) }
    }

    fun release() { active?.stop(); provider?.unbindAll(); prevGl.release(); videoGl.release() }
}
