package com.kameraios.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Mode AI Foto (di perangkat, tanpa internet):
 *  1. Upscale halus jika resolusi kecil (target lebih HD)
 *  2. HDR lokal: angkat bayangan, redam highlight, kontras otomatis
 *  3. Clarity + warna lebih hidup + kurva kontras lembut
 *  4. Denoise ringan + penajaman yang tidak menguatkan noise
 */
object AiEnhancer {

    private const val MAX_PIXELS = 12_600_000L

    fun processAndSave(context: Context, input: File, displayName: String): Boolean {
        val orientation = try {
            ExifInterface(input.absolutePath)
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(input.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return false
        var sample = 1
        while ((bounds.outWidth.toLong() / sample) * (bounds.outHeight.toLong() / sample) > MAX_PIXELS) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inMutable = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        var bmp = BitmapFactory.decodeFile(input.absolutePath, opts) ?: return false
        bmp = enhance(bmp)

        val out = File(context.cacheDir, "ai_out.jpg")
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        bmp.recycle()

        try {
            val ex = ExifInterface(out.absolutePath)
            ex.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
            ex.saveAttributes()
        } catch (_: Exception) {
        }

        val resolver = context.contentResolver
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/KameraIOS")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { o -> out.inputStream().use { it.copyTo(o) } }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            true
        } catch (_: Exception) {
            resolver.delete(uri, null, null)
            false
        } finally {
            out.delete()
        }
    }

    fun enhance(src: Bitmap): Bitmap {
        var bmp = src

        // 1) upscale halus untuk foto beresolusi kecil
        val longSide = max(bmp.width, bmp.height)
        if (longSide < 3600) {
            val sc = min(1.5f, 4800f / longSide)
            if (sc > 1.05f) {
                val nb = Bitmap.createScaledBitmap(
                    bmp, (bmp.width * sc).roundToInt(), (bmp.height * sc).roundToInt(), true,
                )
                if (nb !== bmp) { bmp.recycle(); bmp = nb }
            }
        }
        if (!bmp.isMutable) {
            val m = bmp.copy(Bitmap.Config.ARGB_8888, true)
            bmp.recycle()
            bmp = m
        }

        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)

        // 2) peta luminansi lokal (1/8 resolusi) + histogram
        val sh = 3
        val f = 8
        val lw = (w + f - 1) shr sh
        val lh = (h + f - 1) shr sh
        val sum = FloatArray(lw * lh)
        val cnt = IntArray(lw * lh)
        val hist = IntArray(256)
        for (y in 0 until h) {
            val row = y * w
            val lrow = (y shr sh) * lw
            for (x in 0 until w) {
                val c = px[row + x]
                val l = (((c shr 16) and 255) * 77 + ((c shr 8) and 255) * 150 + (c and 255) * 29) shr 8
                val li = lrow + (x shr sh)
                sum[li] += l.toFloat()
                cnt[li]++
                if ((x and 3) == 0 && (y and 3) == 0) hist[l]++
            }
        }
        var base = FloatArray(lw * lh) { sum[it] / max(cnt[it], 1) / 255f }
        base = boxBlur(base, lw, lh, 2)
        base = boxBlur(base, lw, lh, 2)

        var total = 0
        for (v in hist) total += v
        var acc = 0
        var lo = 0
        var hi = 255
        for (i in 0..255) { acc += hist[i]; if (acc >= total * 0.01f) { lo = i; break } }
        acc = 0
        for (i in 0..255) { acc += hist[i]; if (acc >= total * 0.995f) { hi = i; break } }
        val sLo = lo / 255f * 0.7f
        val range = max(hi / 255f - sLo, 0.5f)
        val gG = (1f / range).coerceIn(1f, 1.25f)

        val gainLut = FloatArray(256) { i ->
            val l = i / 255f
            val sg = (0.40f / max(l, 0.05f)).pow(0.33f).coerceIn(0.92f, 1.8f)
            val hg = if (l > 0.72f) 1f - (l - 0.72f) * 0.6f else 1f
            sg * hg
        }
        val curveLut = IntArray(256) { i ->
            val c = i / 255f
            val s = c * c * (3f - 2f * c)
            ((c + (s - c) * 0.30f).coerceIn(0f, 1f) * 255f).roundToInt()
        }

        val ix0 = IntArray(w)
        val ix1 = IntArray(w)
        val tx = FloatArray(w)
        for (x in 0 until w) {
            val fx = (x + 0.5f) / f - 0.5f
            val i0 = floor(fx).toInt().coerceIn(0, lw - 1)
            ix0[x] = i0
            ix1[x] = min(i0 + 1, lw - 1)
            tx[x] = (fx - i0).coerceIn(0f, 1f)
        }

        // 3) tone mapping lokal + clarity + warna
        val lum = ByteArray(w * h)
        for (y in 0 until h) {
            val fy = (y + 0.5f) / f - 0.5f
            val j0 = floor(fy).toInt().coerceIn(0, lh - 1)
            val j1 = min(j0 + 1, lh - 1)
            val ty = (fy - j0).coerceIn(0f, 1f)
            val r0 = j0 * lw
            val r1 = j1 * lw
            val row = y * w
            for (x in 0 until w) {
                val a = base[r0 + ix0[x]]
                val b = base[r0 + ix1[x]]
                val c2 = base[r1 + ix0[x]]
                val d = base[r1 + ix1[x]]
                val top = a + (b - a) * tx[x]
                val bot = c2 + (d - c2) * tx[x]
                val local = top + (bot - top) * ty
                val gain = gainLut[(local * 255f).toInt().coerceIn(0, 255)]

                val c = px[row + x]
                var r = ((c shr 16) and 255) / 255f
                var g = ((c shr 8) and 255) / 255f
                var bl = (c and 255) / 255f
                val l0 = 0.299f * r + 0.587f * g + 0.114f * bl
                val clar = (l0 - local) * 0.25f
                r = (r * gain - sLo) * gG + clar
                g = (g * gain - sLo) * gG + clar
                bl = (bl * gain - sLo) * gG + clar
                val l1 = 0.299f * r + 0.587f * g + 0.114f * bl
                r = l1 + (r - l1) * 1.14f
                g = l1 + (g - l1) * 1.14f
                bl = l1 + (bl - l1) * 1.14f

                val ri = curveLut[(r * 255f).toInt().coerceIn(0, 255)]
                val gi = curveLut[(g * 255f).toInt().coerceIn(0, 255)]
                val bi = curveLut[(bl * 255f).toInt().coerceIn(0, 255)]
                px[row + x] = (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
                lum[row + x] = ((ri * 77 + gi * 150 + bi * 29) shr 8).toByte()
            }
        }

        // 4) denoise di area datar + penajaman di tepi (coring)
        val coef = FloatArray(256) { dd ->
            val t = ((dd - 3f) / (14f - 3f)).coerceIn(0f, 1f)
            val fct = t * t * (3f - 2f * t)
            fct * 1.05f - 0.5f * (1f - fct)
        }
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val l = lum[i].toInt() and 255
                val s = (lum[i - w - 1].toInt() and 255) + (lum[i - w].toInt() and 255) + (lum[i - w + 1].toInt() and 255) +
                    (lum[i - 1].toInt() and 255) + l + (lum[i + 1].toInt() and 255) +
                    (lum[i + w - 1].toInt() and 255) + (lum[i + w].toInt() and 255) + (lum[i + w + 1].toInt() and 255)
                val diff = l - s / 9
                val dlt = (diff * coef[min(abs(diff), 255)]).roundToInt()
                if (dlt != 0) {
                    val c = px[i]
                    val r = (((c shr 16) and 255) + dlt).coerceIn(0, 255)
                    val g = (((c shr 8) and 255) + dlt).coerceIn(0, 255)
                    val b = ((c and 255) + dlt).coerceIn(0, 255)
                    px[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }

        bmp.setPixels(px, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(a.size)
        val out = FloatArray(a.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var c = 0
            for (k in -r..r) {
                val xx = x + k
                if (xx in 0 until w) { s += a[y * w + xx]; c++ }
            }
            tmp[y * w + x] = s / c
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f; var c = 0
            for (k in -r..r) {
                val yy = y + k
                if (yy in 0 until h) { s += tmp[yy * w + x]; c++ }
            }
            out[y * w + x] = s / c
        }
        return out
    }
}
