package com.kameraios.stab

import android.graphics.Matrix
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Stabilizer offline berbasis gyroscope.
 *
 * 1. Integrasikan kecepatan sudut -> jalur orientasi kamera (mentah).
 * 2. Haluskan jalur itu dengan filter dua arah (tanpa lag, karena offline).
 * 3. Selisih (mentah - halus) = guncangan -> digeser/diputar balik per frame.
 *
 * Aplikasi dikunci portrait, jadi sumbu perangkat dipetakan langsung:
 *   gyro Y -> geser horizontal, gyro X -> geser vertikal, gyro Z -> roll.
 * Jika arah koreksi terasa terbalik di HP kamu, ubah tanda di [SIGN_X], [SIGN_Y], [SIGN_ROLL].
 */
class GyroStabilizer(
    private val d: GyroData,
    private val aspect: Float,          // lebar/tinggi frame video (setelah rotasi)
    smoothSec: Float = 1.0f,            // makin besar makin "tripod"
    syncOffsetMs: Float = 0f,           // geser sinkron gyro vs video
    private val crop: Float = 0.12f,    // zoom tambahan agar tepi tidak terlihat
) {
    private val step = 0.01f // grid 100 Hz
    private val n: Int
    private val dx: FloatArray
    private val dy: FloatArray
    private val dz: FloatArray
    private val offsetSec = syncOffsetMs / 1000f

    init {
        val m = d.timesNs.size
        if (m < 3) {
            n = 2
            dx = FloatArray(2); dy = FloatArray(2); dz = FloatArray(2)
        } else {
            val cx = FloatArray(m)
            val cy = FloatArray(m)
            val cz = FloatArray(m)
            for (i in 1 until m) {
                val dt = (d.timesNs[i] - d.timesNs[i - 1]) * 1e-9f
                cx[i] = cx[i - 1] + 0.5f * (d.wx[i] + d.wx[i - 1]) * dt
                cy[i] = cy[i - 1] + 0.5f * (d.wy[i] + d.wy[i - 1]) * dt
                cz[i] = cz[i - 1] + 0.5f * (d.wz[i] + d.wz[i - 1]) * dt
            }
            val dur = (d.timesNs[m - 1] - d.t0Ns) * 1e-9f
            n = max(2, (dur / step).toInt() + 2)
            val rx = FloatArray(n)
            val ry = FloatArray(n)
            val rz = FloatArray(n)
            var j = 0
            for (k in 0 until n) {
                val tk = d.t0Ns + (k * step * 1e9).toLong()
                while (j < m - 2 && d.timesNs[j + 1] < tk) j++
                val span = (d.timesNs[j + 1] - d.timesNs[j]).toDouble()
                val f = if (span <= 0.0) 0f else ((tk - d.timesNs[j]) / span).toFloat().coerceIn(0f, 1f)
                rx[k] = cx[j] * (1 - f) + cx[j + 1] * f
                ry[k] = cy[j] * (1 - f) + cy[j + 1] * f
                rz[k] = cz[j] * (1 - f) + cz[j + 1] * f
            }
            val half = max(1, (smoothSec / step / 2f).roundToInt())
            dx = diff(rx, half)
            dy = diff(ry, half)
            dz = diff(rz, half)
        }
    }

    private fun diff(raw: FloatArray, half: Int): FloatArray {
        val s = box(box(raw, half), half)
        return FloatArray(raw.size) { raw[it] - s[it] }
    }

    private fun box(a: FloatArray, half: Int): FloatArray {
        val len = a.size
        val p = DoubleArray(len + 1)
        for (i in 0 until len) p[i + 1] = p[i] + a[i]
        return FloatArray(len) { i ->
            val lo = max(0, i - half)
            val hi = min(len - 1, i + half)
            ((p[hi + 1] - p[lo]) / (hi - lo + 1)).toFloat()
        }
    }

    /** Matriks NDC untuk frame pada waktu [ptsUs] (mikrodetik sejak awal video). */
    fun matrixAt(ptsUs: Long): Matrix {
        val pos = ((ptsUs / 1_000_000f + offsetSec) / step).coerceIn(0f, (n - 1).toFloat())
        val i = min(pos.toInt(), n - 2)
        val f = pos - i
        val ax = dx[i] * (1 - f) + dx[i + 1] * f
        val ay = dy[i] * (1 - f) + dy[i + 1] * f
        val az = dz[i] * (1 - f) + dz[i + 1] * f

        val lim = crop * 0.7f
        val sx = (SIGN_X * tan(ay) / d.tanHalfH).coerceIn(-lim, lim)
        val sy = (SIGN_Y * tan(ax) / d.tanHalfV).coerceIn(-lim, lim)
        val roll = (SIGN_ROLL * az).coerceIn(-0.05f, 0.05f)
        val rollDeg = Math.toDegrees(roll.toDouble()).toFloat()
        val s = 1f + crop

        return Matrix().apply {
            postScale(aspect, 1f)
            postRotate(rollDeg)
            postScale(1f / aspect, 1f)
            postScale(s, s)
            postTranslate(sx, sy)
        }
    }

    companion object {
        const val SIGN_X = -1f
        const val SIGN_Y = 1f
        const val SIGN_ROLL = 1f
    }
}

@UnstableApi
class StabEffect(private val stabilizer: GyroStabilizer) : MatrixTransformation {
    override fun getMatrix(presentationTimeUs: Long): Matrix = stabilizer.matrixAt(presentationTimeUs)
}
