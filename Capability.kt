package cam

import android.app.ActivityManager
import android.content.Context
import android.hardware.camera2.CameraCharacteristics as C
import android.hardware.camera2.CameraManager
import android.os.Environment
import android.os.StatFs
import android.util.Range

data class Caps(
    val level: String, val manual: Boolean, val raw: Boolean, val tenBit: Boolean,
    val iso: Range<Int>?, val exposureNs: Range<Long>?, val fps: List<Int>, val lowRam: Boolean
) { val burst get() = if (lowRam) 3 else 5 }

fun detectCaps(ctx: Context): Caps {
    val cm = ctx.getSystemService(CameraManager::class.java)
    val id = cm.cameraIdList.first { cm.getCameraCharacteristics(it)[C.LENS_FACING] == C.LENS_FACING_BACK }
    val c = cm.getCameraCharacteristics(id)
    val a = c[C.REQUEST_AVAILABLE_CAPABILITIES] ?: intArrayOf()
    val iso = c[C.SENSOR_INFO_SENSITIVITY_RANGE]
    val exp = c[C.SENSOR_INFO_EXPOSURE_TIME_RANGE]
    val level = when (c[C.INFO_SUPPORTED_HARDWARE_LEVEL]) {
        C.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        C.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        C.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        C.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        else -> "EXTERNAL"
    }
    val ranges = c[C.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES].orEmpty()
    val mem = ActivityManager.MemoryInfo().also { ctx.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
    return Caps(
        level,
        manual = C.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in a && iso != null && exp != null,
        raw = C.REQUEST_AVAILABLE_CAPABILITIES_RAW in a,
        tenBit = C.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT in a,
        iso = iso, exposureNs = exp,
        fps = listOf(24, 30, 60).filter { f -> ranges.any { it.lower == f && it.upper == f } },
        lowRam = mem.totalMem < 7L * 1024 * 1024 * 1024
    )
}

fun freeBytes(): Long = StatFs(Environment.getExternalStorageDirectory().path).availableBytes
