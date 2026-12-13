package com.kameraios.stab

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.abs
import kotlin.math.atan
import kotlin.math.exp
import kotlin.math.tan

/**
 * Stabilizer LIVE berbasis gyroscope (EIS software).
 * Gyro diintegrasi -> jalur orientasi mentah, lalu dihaluskan (dua filter berurutan).
 * Selisih (mentah - halus) = guncangan -> gambar digeser/diputar balik di shader GPU,
 * jadi berlaku di preview DAN di video yang direkam.
 */
class LiveStabilizer(context: Context) : SensorEventListener {

    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    val available: Boolean get() = gyro != null

    @Volatile private var tanHalfH = 0.55f
    @Volatile private var tanHalfV = 0.75f
    @Volatile private var front = false
    @Volatile private var tau = 0.35f
    @Volatile private var crop = 0.12f
    @Volatile var invert = false          // balik arah koreksi bila terasa terbalik di HP
    @Volatile var applying = true         // true: koreksi dipakai di video; false: hanya merekam gyro

    // ---- log gyro untuk stabilizer galeri (gerak yang tersisa di video hasil rekam) ----
    private val logLock = Any()
    @Volatile private var logging = false
    private var lt = LongArray(8192)
    private var lx = FloatArray(8192)
    private var ly = FloatArray(8192)
    private var lz = FloatArray(8192)
    private var ln = 0

    private val n = 1024
    private val ts = LongArray(n)
    private val sxA = FloatArray(n)
    private val syA = FloatArray(n)
    private val rlA = FloatArray(n)
    private var head = -1
    private var count = 0
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var running = false

    private var lastT = 0L
    private var rx = 0.0; private var ry = 0.0; private var rz = 0.0
    private var a1x = 0.0; private var a1y = 0.0; private var a1z = 0.0
    private var a2x = 0.0; private var a2y = 0.0; private var a2z = 0.0

    fun configure(tanH: Float, tanV: Float, frontCam: Boolean, tauSec: Float, cropZoom: Float) {
        tanHalfH = tanH; tanHalfV = tanV; front = frontCam; tau = tauSec; crop = cropZoom
    }

    @Synchronized
    fun start() {
        val g = gyro ?: return
        stop()
        synchronized(lock) {
            head = -1; count = 0; lastT = 0L
            rx = 0.0; ry = 0.0; rz = 0.0
            a1x = 0.0; a1y = 0.0; a1z = 0.0
            a2x = 0.0; a2y = 0.0; a2z = 0.0
        }
        val th = HandlerThread("kameraios-livestab").also { it.start() }
        thread = th
        running = sm.registerListener(this, g, 5000, Handler(th.looper)) // 200 Hz (tanpa izin khusus)
    }

    @Synchronized
    fun stop() {
        if (running) sm.unregisterListener(this)
        running = false
        thread?.quitSafely()
        thread = null
    }

    override fun onSensorChanged(e: SensorEvent) {
        val t = e.timestamp
        if (lastT == 0L) { lastT = t; return }
        val dt = ((t - lastT) * 1e-9).coerceIn(0.0, 0.05)
        lastT = t
        rx += e.values[0] * dt
        ry += e.values[1] * dt
        rz += e.values[2] * dt

        val p2x = a2x; val p2y = a2y; val p2z = a2z
        val a = 1.0 - exp(-dt / tau.toDouble())
        a1x += (rx - a1x) * a; a2x += (a1x - a2x) * a
        a1y += (ry - a1y) * a; a2y += (a1y - a2y) * a
        a1z += (rz - a1z) * a; a2z += (a1z - a2z) * a

        var dx = rx - a2x
        var dy = ry - a2y
        var dz = rz - a2z

        // batas koreksi = ruang crop yang tersedia; jika lewat, jalur halus ikut menyusul
        val lim = (crop / (1f + crop) * 0.9f).toDouble()
        val maxX = atan(lim * tanHalfV)
        val maxY = atan(lim * tanHalfH)
        val maxZ = 0.05
        if (abs(dx) > maxX) { val c = if (dx > 0) maxX else -maxX; a1x += dx - c; a2x += dx - c; dx = c }
        if (abs(dy) > maxY) { val c = if (dy > 0) maxY else -maxY; a1y += dy - c; a2y += dy - c; dy = c }
        if (abs(dz) > maxZ) { val c = if (dz > 0) maxZ else -maxZ; a1z += dz - c; a2z += dz - c; dz = c }

        if (logging && dt > 0.0) {
            // gerak yang MASIH ada di video: laju jalur halus bila koreksi dipakai, selain itu gyro mentah
            val ox = if (applying) ((a2x - p2x) / dt).toFloat() else e.values[0]
            val oy = if (applying) ((a2y - p2y) / dt).toFloat() else e.values[1]
            val oz = if (applying) ((a2z - p2z) / dt).toFloat() else e.values[2]
            synchronized(logLock) {
                if (ln == lt.size) {
                    val c = lt.size * 2
                    lt = lt.copyOf(c); lx = lx.copyOf(c); ly = ly.copyOf(c); lz = lz.copyOf(c)
                }
                lt[ln] = t; lx[ln] = ox; ly[ln] = oy; lz[ln] = oz; ln++
            }
        }

        val sign = (if (front) -1f else 1f) * (if (invert) -1f else 1f)
        val sx = (-sign * tan(dy) / tanHalfH).toFloat()
        val sy = (sign * tan(dx) / tanHalfV).toFloat()
        val roll = dz.toFloat()

        synchronized(lock) {
            head = (head + 1) % n
            ts[head] = t
            sxA[head] = sx; syA[head] = sy; rlA[head] = roll
            if (count < n) count++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    fun beginLog() { synchronized(logLock) { ln = 0 }; logging = true }

    /** Hentikan log; hasil: waktu, wx, wy, wz (laju sudut sisa di video). */
    fun endLog(): GyroLog? {
        logging = false
        synchronized(logLock) {
            if (ln < 3) return null
            return GyroLog(lt.copyOf(ln), lx.copyOf(ln), ly.copyOf(ln), lz.copyOf(ln))
        }
    }

    class GyroLog(val t: LongArray, val x: FloatArray, val y: FloatArray, val z: FloatArray)

    /** Koreksi (geser x, geser y dalam NDC, roll rad) untuk frame dengan timestamp [tsNs]. */
    fun lookup(tsNs: Long, out: FloatArray) {
        synchronized(lock) {
            if (count == 0) { out[0] = 0f; out[1] = 0f; out[2] = 0f; return }
            var i = head
            var steps = 0
            while (steps < count - 1 && ts[i] > tsNs) { i = (i - 1 + n) % n; steps++ }
            if (i == head || ts[i] > tsNs) {
                out[0] = sxA[i]; out[1] = syA[i]; out[2] = rlA[i]; return
            }
            val j = (i + 1) % n
            val span = (ts[j] - ts[i]).coerceAtLeast(1L)
            val f = ((tsNs - ts[i]).toFloat() / span.toFloat()).coerceIn(0f, 1f)
            out[0] = sxA[i] + (sxA[j] - sxA[i]) * f
            out[1] = syA[i] + (syA[j] - syA[i]) * f
            out[2] = rlA[i] + (rlA[j] - rlA[i]) * f
        }
    }
}
