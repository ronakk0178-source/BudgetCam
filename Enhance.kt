package cam

import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.provider.MediaStore
import java.io.File
import kotlin.math.abs

/** STUB: no model is bundled. Plug a TFLite/MediaPipe segmenter in here. */
fun interface Segmenter { fun mask(bitmap: Bitmap): Bitmap? }
val stubSegmenter = Segmenter { null }

/** Real on-device processing: translation-only alignment, exposure fusion, edge-aware denoise, in strips. */
object Hdr {
    private fun thumb(f: File): Triple<BooleanArray, Int, Int> {
        val b = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = 8 })
        val p = IntArray(b.width * b.height); b.getPixels(p, 0, b.width, 0, 0, b.width, b.height)
        val l = IntArray(p.size) { luma(p[it]) }
        val median = l.sortedArray()[l.size / 2]
        return Triple(BooleanArray(l.size) { l[it] > median }, b.width, b.height).also { b.recycle() }
    }
    private fun luma(c: Int) = (Color.red(c) * 2 + Color.green(c) * 7 + Color.blue(c)) / 10

    private fun shift(a: Triple<BooleanArray, Int, Int>, b: Triple<BooleanArray, Int, Int>): Pair<Int, Int> {
        var best = Int.MAX_VALUE; var r = 0 to 0
        val (pa, w, h) = a
        for (dy in -8..8) for (dx in -8..8) {
            var e = 0
            for (y in 8 until h - 8 step 3) for (x in 8 until w - 8 step 3)
                if (pa[y * w + x] != b.first[(y + dy) * w + x + dx]) e++
            if (e < best) { best = e; r = dx * 8 to dy * 8 }
        }
        return r
    }

    @Suppress("DEPRECATION")
    fun merge(ctx: Context, files: List<File>, lowRam: Boolean) {
        val s = if (lowRam) 2 else 1
        val ref = thumb(files[0])
        val shifts = files.map { shift(ref, thumb(it)) }
        val dec = files.map { BitmapRegionDecoder.newInstance(it.path, false)!! }
        val w = dec[0].width; val h = dec[0].height; val ow = w / s; val oh = h / s
        val out = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888)
        try {
            val opt = BitmapFactory.Options().apply { inSampleSize = s }
            var y0 = 0
            while (y0 < oh) {
                val rows = minOf(128, oh - y0)
                val acc = FloatArray(ow * rows * 3); val wt = FloatArray(ow * rows)
                for ((i, d) in dec.withIndex()) {
                    val (sx, sy) = shifts[i]
                    val top = (y0 * s - 64).coerceAtLeast(0)
                    val b = d.decodeRegion(Rect(0, top, w, ((y0 + rows) * s + 64).coerceAtMost(h)), opt)
                    val p = IntArray(b.width * b.height); b.getPixels(p, 0, b.width, 0, 0, b.width, b.height)
                    for (y in 0 until rows) for (x in 0 until ow) {
                        val xx = (x + sx / s).coerceIn(0, b.width - 1)
                        val yy = (y0 + y + sy / s - top / s).coerceIn(0, b.height - 1)
                        val c = p[yy * b.width + xx]
                        val k = y * ow + x
                        val q = 1.05f - abs(luma(c) - 128) / 128f
                        acc[k * 3] += q * Color.red(c); acc[k * 3 + 1] += q * Color.green(c); acc[k * 3 + 2] += q * Color.blue(c)
                        wt[k] += q
                    }
                    b.recycle()
                }
                val px = IntArray(ow * rows) { Color.rgb((acc[it * 3] / wt[it]).toInt(), (acc[it * 3 + 1] / wt[it]).toInt(), (acc[it * 3 + 2] / wt[it]).toInt()) }
                out.setPixels(denoise(px, ow, rows), 0, ow, 0, y0, ow, rows)
                y0 += rows
            }
            save(ctx, out, ExifInterface(files[0].path).getAttribute(ExifInterface.TAG_ORIENTATION))
        } finally { out.recycle(); dec.forEach { it.recycle() } }
    }

    private fun denoise(p: IntArray, w: Int, h: Int): IntArray {
        val o = p.copyOf()
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val c = p[y * w + x]; val l = luma(c); var r = 0; var g = 0; var b = 0; var n = 0
            for (j in -1..1) for (i in -1..1) {
                val q = p[(y + j) * w + x + i]
                if (abs(luma(q) - l) < 10) { r += Color.red(q); g += Color.green(q); b += Color.blue(q); n++ }
            }
            o[y * w + x] = Color.rgb(r / n, g / n, b / n)
        }
        return o
    }

    private fun save(ctx: Context, b: Bitmap, orientation: String?) {
        val cr = ctx.contentResolver
        val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "HDR_${System.currentTimeMillis()}.jpg")
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/BudgetCam")
        }) ?: error("Cannot create file")
        try {
            cr.openOutputStream(uri)!!.use { check(b.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
            if (orientation != null) cr.openFileDescriptor(uri, "rw")!!.use { fd ->
                ExifInterface(fd.fileDescriptor).apply { setAttribute(ExifInterface.TAG_ORIENTATION, orientation); saveAttributes() }
            }
        } catch (e: Exception) { cr.delete(uri, null, null); throw e }
    }
}
