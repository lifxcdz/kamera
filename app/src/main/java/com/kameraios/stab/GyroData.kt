package com.kameraios.stab

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Data gyroscope yang direkam bersama video (mode Stabilizer "Pro").
 * Waktu semua sampel memakai jam realtime perangkat (nanodetik).
 * t0Ns = perkiraan waktu frame pertama video.
 */
class GyroData(
    val t0Ns: Long,
    val tanHalfH: Float,
    val tanHalfV: Float,
    val timesNs: LongArray,
    val wx: FloatArray,
    val wy: FloatArray,
    val wz: FloatArray,
) {
    fun write(file: File) {
        file.parentFile?.mkdirs()
        DataOutputStream(BufferedOutputStream(FileOutputStream(file))).use { o ->
            o.writeInt(MAGIC)
            o.writeLong(t0Ns)
            o.writeFloat(tanHalfH)
            o.writeFloat(tanHalfV)
            o.writeInt(timesNs.size)
            for (i in timesNs.indices) {
                o.writeLong(timesNs[i])
                o.writeFloat(wx[i])
                o.writeFloat(wy[i])
                o.writeFloat(wz[i])
            }
        }
    }

    companion object {
        private const val MAGIC = 0x4B47594F

        fun read(file: File): GyroData? {
            if (!file.exists()) return null
            return try {
                DataInputStream(BufferedInputStream(FileInputStream(file))).use { i ->
                    if (i.readInt() != MAGIC) return null
                    val t0 = i.readLong()
                    val th = i.readFloat()
                    val tv = i.readFloat()
                    val n = i.readInt()
                    val t = LongArray(n)
                    val x = FloatArray(n)
                    val y = FloatArray(n)
                    val z = FloatArray(n)
                    for (k in 0 until n) {
                        t[k] = i.readLong()
                        x[k] = i.readFloat()
                        y[k] = i.readFloat()
                        z[k] = i.readFloat()
                    }
                    GyroData(t0, th, tv, t, x, y, z)
                }
            } catch (e: Exception) {
                null
            }
        }
    }
}
