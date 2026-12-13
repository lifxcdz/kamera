package com.kameraios.stab

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread

/** Merekam gyroscope ~200 Hz selama video direkam. */
class GyroRecorder(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val lock = Any()
    private var thread: HandlerThread? = null

    private var t = LongArray(8192)
    private var x = FloatArray(8192)
    private var y = FloatArray(8192)
    private var z = FloatArray(8192)
    private var n = 0

    val available: Boolean get() = gyro != null

    fun start(): Boolean {
        val g = gyro ?: return false
        synchronized(lock) { n = 0 }
        val th = HandlerThread("kameraios-gyro").also { it.start() }
        thread = th
        return sm.registerListener(this, g, 5000, Handler(th.looper)) // 5000 µs = 200 Hz
    }

    fun stop() {
        sm.unregisterListener(this)
        thread?.quitSafely()
        thread = null
    }

    fun snapshot(t0Ns: Long, tanH: Float, tanV: Float): GyroData = synchronized(lock) {
        GyroData(t0Ns, tanH, tanV, t.copyOf(n), x.copyOf(n), y.copyOf(n), z.copyOf(n))
    }

    override fun onSensorChanged(e: SensorEvent) {
        synchronized(lock) {
            if (n == t.size) {
                val c = t.size * 2
                t = t.copyOf(c); x = x.copyOf(c); y = y.copyOf(c); z = z.copyOf(c)
            }
            t[n] = e.timestamp
            x[n] = e.values[0]
            y[n] = e.values[1]
            z[n] = e.values[2]
            n++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
