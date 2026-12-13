package com.kameraios.camera

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.kameraios.stab.LiveStabilizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val TAG = "CinematicProcessor"
private const val EGL_RECORDABLE_ANDROID = 0x3142

/**
 * Satu jalur GPU untuk Preview + Video:
 *  - Stabilizer gyro live (geser/putar balik + crop) -> masuk ke preview dan file video.
 *  - Blur sinematik otomatis: ORANG terdeteksi (ML Kit) tetap tajam, latar di-blur halus ala iPhone.
 *    Tanpa orang: benda di tengah/yang diketuk dicari lewat warna. Transisi mask dihaluskan antar-frame.
 */
class CinematicProcessor : SurfaceProcessor {

    private val thread = HandlerThread("kameraios-gl").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    // ---- parameter yang diubah dari UI ----
    @Volatile var cinematic = false
    @Volatile var focusX = 0.5f          // 0..1, kiri->kanan
    @Volatile var focusY = 0.5f          // 0..1, bawah->atas (koordinat GL)
    @Volatile var strength = 0.7f        // 0..1
    @Volatile var focusRadius = 0.13f
    @Volatile var stab: LiveStabilizer? = null
    @Volatile var stabZoom = 1f
    @Volatile var tsRealtime = true
    @Volatile var armFirst = false       // minta catat timestamp frame pertama (untuk sidecar gyro galeri)
    @Volatile var firstTsNs = 0L

    private val stabVals = FloatArray(3)

    // ---- state GL (hanya diakses di thread GL) ----
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var vertexBuf: FloatBuffer? = null

    private var uMaskPrev = 0; private var uMaskMix = 0
    private var uBlur = 0; private var uMode = 0; private var uTexel = 0; private var uBlurR = 0
    private var sFbo1 = 0; private var sTex1 = 0; private var sFbo2 = 0; private var sTex2 = 0
    private var smallW = 0; private var smallH = 0
    private var uTex = 0; private var uMask = 0; private var uTexMatrix = 0; private var uAspect = 0
    private var uCinematic = 0; private var uStrength = 0
    private var uStabShift = 0; private var uRot = 0; private var uStabZoom = 0
    private var aPosition = 0

    private var oesTex = 0
    private var inputTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val texMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)
    private var released = false

    // ---- analisis subjek (mask) ----
    private var maskTexA = 0
    private var maskTexB = 0
    private var curIsA = true
    private var mixFrames = 100
    private val period = 4
    private var segmenter: Segmenter? = null
    private var segBusy = false
    private var person = FloatArray(0)
    private var personCoverage = 0f
    private var personValid = false
    private var fbo = 0
    private var fboTex = 0
    private var anW = 0
    private var anH = 0
    private var frameNo = 0
    private var readBuf: ByteBuffer? = null
    private var maskBytes: ByteBuffer? = null
    private var cr = FloatArray(0)
    private var vis = BooleanArray(0)
    private var queue = IntArray(0)
    private var m1 = FloatArray(0)
    private var m2 = FloatArray(0)
    private var prev = FloatArray(0)
    private var prevValid = false

    override fun onInputSurface(request: SurfaceRequest) {
        if (released) { request.willNotProvideSurface(); return }
        try {
            ensureGl()
            val tex = IntArray(1)
            GLES20.glGenTextures(1, tex, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            oesTex = tex[0]

            val st = SurfaceTexture(oesTex)
            st.setDefaultBufferSize(request.resolution.width, request.resolution.height)
            val surface = Surface(st)
            inputTexture = st
            inputSurface = surface
            st.setOnFrameAvailableListener({ drawFrame() }, handler)

            request.provideSurface(surface, executor) {
                st.setOnFrameAvailableListener(null)
                if (inputTexture === st) {
                    inputTexture = null
                    inputSurface = null
                }
                surface.release()
                st.release()
                GLES20.glDeleteTextures(1, intArrayOf(tex[0]), 0)
            }
        } catch (t: Throwable) {
            Log.e(TAG, "onInputSurface gagal", t)
            request.willNotProvideSurface()
        }
    }

    override fun onOutputSurface(surfaceOutput: SurfaceOutput) {
        if (released) { surfaceOutput.close(); return }
        try {
            ensureGl()
            val surface = surfaceOutput.getSurface(executor) {
                val es = outputs.remove(surfaceOutput)
                if (es != null) EGL14.eglDestroySurface(eglDisplay, es)
                surfaceOutput.close()
            }
            val es = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, surface, intArrayOf(EGL14.EGL_NONE), 0)
            outputs[surfaceOutput] = es
        } catch (t: Throwable) {
            Log.e(TAG, "onOutputSurface gagal", t)
            surfaceOutput.close()
        }
    }

    private fun drawFrame() {
        val st = inputTexture ?: return
        try {
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            val ts = st.timestamp
            mixFrames++

            val off = if (tsRealtime) 0L else SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            if (armFirst) { firstTsNs = ts + off; armFirst = false }
            val sb = stab
            if (sb != null && stabZoom > 1.001f) {
                sb.lookup(ts + off, stabVals)
            } else {
                stabVals[0] = 0f; stabVals[1] = 0f; stabVals[2] = 0f
            }
            val cin = cinematic

            var first = true
            val snapshot = outputs.entries.toList()
            for ((output, es) in snapshot) {
                EGL14.eglMakeCurrent(eglDisplay, es, es, eglContext)
                output.updateTransformMatrix(outMatrix, texMatrix)
                val w = output.size.width
                val h = output.size.height
                if (first && cin) {
                    if (frameNo++ % period == 0) analyze(w, h)
                }
                first = false
                val aspect = w.toFloat() / h.toFloat()
                if (cin && strength > 0.02f) {
                    // Blur dihitung di gambar KECIL (hemat GPU -> tidak patah-patah), lalu dikomposit ke gambar penuh
                    ensureSmall(w, h)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sFbo1)
                    GLES20.glViewport(0, 0, smallW, smallH)
                    setup(aspect, true, true, 1f, 0)
                    drawQuad()
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, sFbo2)
                    GLES20.glViewport(0, 0, smallW, smallH)
                    setup(aspect, true, true, 2f, sTex1)
                    drawQuad()
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    GLES20.glViewport(0, 0, w, h)
                    setup(aspect, true, true, 0f, sTex2)
                    drawQuad()
                } else {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                    GLES20.glViewport(0, 0, w, h)
                    setup(aspect, false, true, 0f, 0)
                    drawQuad()
                }
                EGLExt.eglPresentationTimeANDROID(eglDisplay, es, ts)
                EGL14.eglSwapBuffers(eglDisplay, es)
            }
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        } catch (t: Throwable) {
            Log.e(TAG, "drawFrame gagal", t)
        }
    }

    private fun setup(aspect: Float, cin: Boolean, stabOn: Boolean, mode: Float = 0f, blurTex: Int = 0) {
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (curIsA) maskTexA else maskTexB)
        GLES20.glUniform1i(uMask, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (curIsA) maskTexB else maskTexA)
        GLES20.glUniform1i(uMaskPrev, 2)
        GLES20.glUniform1f(uMaskMix, min(1f, mixFrames.toFloat() / period))
        GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (blurTex != 0) blurTex else maskTexA)
        GLES20.glUniform1i(uBlur, 3)
        GLES20.glUniform1f(uMode, mode)
        GLES20.glUniform2f(uTexel, 1f / max(smallW, 1), 1f / max(smallH, 1))
        GLES20.glUniform1f(uBlurR, strength * 0.022f)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, outMatrix, 0)
        GLES20.glUniform1f(uAspect, aspect)
        GLES20.glUniform1f(uCinematic, if (cin) 1f else 0f)
        GLES20.glUniform1f(uStrength, strength)
        if (stabOn) {
            val roll = stabVals[2]
            GLES20.glUniform2f(uStabShift, stabVals[0] * 0.5f, stabVals[1] * 0.5f)
            GLES20.glUniform2f(uRot, cos(roll), sin(roll))
            GLES20.glUniform1f(uStabZoom, stabZoom)
        } else {
            GLES20.glUniform2f(uStabShift, 0f, 0f)
            GLES20.glUniform2f(uRot, 1f, 0f)
            GLES20.glUniform1f(uStabZoom, 1f)
        }
    }

    private fun drawQuad() {
        val vb = vertexBuf!!
        vb.position(0)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 8, vb)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
    }

    private fun ensureSmall(w: Int, h: Int) {
        val sw = 256
        val sh = (sw * h.toFloat() / w.toFloat()).roundToInt().coerceIn(128, 640)
        if (sw == smallW && sh == smallH) return
        val a = IntArray(1)
        if (sFbo1 == 0) {
            GLES20.glGenFramebuffers(1, a, 0); sFbo1 = a[0]
            GLES20.glGenFramebuffers(1, a, 0); sFbo2 = a[0]
            GLES20.glGenTextures(1, a, 0); sTex1 = a[0]
            GLES20.glGenTextures(1, a, 0); sTex2 = a[0]
        }
        for (pair in listOf(Pair(sTex1, sFbo1), Pair(sTex2, sFbo2))) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, pair.first)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, sw, sh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, pair.second)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, pair.first, 0)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        smallW = sw
        smallH = sh
    }

    // ------------------------------------------------------------------ analisis subjek

    private fun ensureAnalysis(aw: Int, ah: Int) {
        if (anW == aw && anH == ah) return
        if (fbo == 0) {
            val a = IntArray(1)
            GLES20.glGenFramebuffers(1, a, 0); fbo = a[0]
            GLES20.glGenTextures(1, a, 0); fboTex = a[0]
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTex)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, aw, ah, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTex, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        val n = aw * ah
        readBuf = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder())
        maskBytes = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder())
        cr = FloatArray(n * 3)
        vis = BooleanArray(n)
        queue = IntArray(n)
        m1 = FloatArray(n)
        m2 = FloatArray(n)
        prev = FloatArray(n)
        prevValid = false
        person = FloatArray(n)
        personValid = false
        anW = aw
        anH = ah
    }

    private fun analyze(outW: Int, outH: Int) {
        val aw = 96
        val ah = (aw * outH.toFloat() / outW.toFloat()).roundToInt().coerceIn(96, 220)
        ensureAnalysis(aw, ah)

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, aw, ah)
        setup(outW.toFloat() / outH.toFloat(), false, false)
        drawQuad()
        val rb = readBuf ?: return
        rb.position(0)
        GLES20.glReadPixels(0, 0, aw, ah, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rb)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        requestPerson(aw, ah)
        computeMask(aw, ah)

        val mb = maskBytes ?: return
        mb.position(0)
        val target = if (curIsA) maskTexB else maskTexA
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, aw, ah, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, mb)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        curIsA = !curIsA      // mask lama jadi "prev", mask baru "cur" -> cross-fade halus di shader
        mixFrames = 0
    }

    // ---- deteksi orang (ML Kit Selfie Segmentation, model bawaan, jalan offline) ----

    private fun getSegmenter(): Segmenter? {
        segmenter?.let { return it }
        return try {
            Segmentation.getClient(
                SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.STREAM_MODE)
                    .build(),
            ).also { segmenter = it }
        } catch (t: Throwable) {
            Log.e(TAG, "segmenter gagal", t)
            null
        }
    }

    private fun requestPerson(aw: Int, ah: Int) {
        if (segBusy) return
        val seg = getSegmenter() ?: return
        val rb = readBuf ?: return
        val ints = IntArray(aw * ah)
        for (yb in 0 until ah) {
            val sy = ah - 1 - yb               // GL baris 0 = bawah -> bitmap baris 0 = atas
            for (x in 0 until aw) {
                val o = (sy * aw + x) * 4
                val r = rb.get(o).toInt() and 0xFF
                val g = rb.get(o + 1).toInt() and 0xFF
                val b = rb.get(o + 2).toInt() and 0xFF
                ints[yb * aw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(aw, ah, Bitmap.Config.ARGB_8888)
        bmp.setPixels(ints, 0, aw, 0, 0, aw, ah)
        segBusy = true
        try {
            seg.process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener(executor) { m ->
                    segBusy = false
                    if (aw != anW || ah != anH) return@addOnSuccessListener
                    val buf = m.buffer
                    val mw = m.width
                    val mh = m.height
                    var cov = 0
                    for (gy in 0 until ah) {
                        val by = ah - 1 - gy
                        val sy = (by * mh / ah).coerceIn(0, mh - 1)
                        for (gx in 0 until aw) {
                            val sx = (gx * mw / aw).coerceIn(0, mw - 1)
                            val v = buf.getFloat((sy * mw + sx) * 4)
                            person[gy * aw + gx] = v
                            if (v > 0.5f) cov++
                        }
                    }
                    personCoverage = cov.toFloat() / (aw * ah)
                    personValid = true
                }
                .addOnFailureListener(executor) { segBusy = false }
        } catch (t: Throwable) {
            segBusy = false
        }
    }

    /**
     * Cari area benda di sekitar titik fokus: region-growing berdasarkan kemiripan warna
     * dan batas tepi pada gambar kecil. Jika hasilnya tidak masuk akal, pakai lingkaran di titik fokus.
     */
    private fun computeMask(aw: Int, ah: Int) {
        val n = aw * ah
        val buf = readBuf ?: return
        for (i in 0 until n) {
            cr[i * 3] = (buf.get(i * 4).toInt() and 0xFF) / 255f
            cr[i * 3 + 1] = (buf.get(i * 4 + 1).toInt() and 0xFF) / 255f
            cr[i * 3 + 2] = (buf.get(i * 4 + 2).toInt() and 0xFF) / 255f
        }
        val fx = focusX
        val fy = focusY
        val sxg = (fx * (aw - 1)).roundToInt().coerceIn(0, aw - 1)
        val syg = (fy * (ah - 1)).roundToInt().coerceIn(0, ah - 1)

        var sr = 0f; var sg = 0f; var sb = 0f; var c = 0
        for (dy in -1..1) for (dx in -1..1) {
            val x = sxg + dx
            val y = syg + dy
            if (x in 0 until aw && y in 0 until ah) {
                val idx = (y * aw + x) * 3
                sr += cr[idx]; sg += cr[idx + 1]; sb += cr[idx + 2]; c++
            }
        }
        sr /= c; sg /= c; sb /= c

        vis.fill(false)
        var head = 0
        var tail = 0
        val s0 = syg * aw + sxg
        queue[tail++] = s0
        vis[s0] = true
        val dxs = intArrayOf(1, -1, 0, 0)
        val dys = intArrayOf(0, 0, 1, -1)
        while (head < tail) {
            val p = queue[head++]
            val px = p % aw
            val py = p / aw
            val pr = cr[p * 3]; val pg = cr[p * 3 + 1]; val pb = cr[p * 3 + 2]
            for (k in 0..3) {
                val nx = px + dxs[k]
                val ny = py + dys[k]
                if (nx < 0 || ny < 0 || nx >= aw || ny >= ah) continue
                val q = ny * aw + nx
                if (vis[q]) continue
                val qr = cr[q * 3]; val qg = cr[q * 3 + 1]; val qb = cr[q * 3 + 2]
                val ds = (qr - sr) * (qr - sr) + (qg - sg) * (qg - sg) + (qb - sb) * (qb - sb)
                val dn = (qr - pr) * (qr - pr) + (qg - pg) * (qg - pg) + (qb - pb) * (qb - pb)
                if (ds < 0.07f && dn < 0.0081f) {
                    vis[q] = true
                    queue[tail++] = q
                }
            }
        }
        val region = tail >= 8 && tail <= (n * 0.55f).toInt()
        val aspect = aw.toFloat() / ah.toFloat()
        val rDisc = if (region) 0.05f else focusRadius
        for (y in 0 until ah) {
            for (x in 0 until aw) {
                val i = y * aw + x
                var v = if (region && vis[i]) 1f else 0f
                val ddx = (x / (aw - 1f) - fx) * aspect
                val ddy = y / (ah - 1f) - fy
                if (sqrt(ddx * ddx + ddy * ddy) < rDisc) v = 1f
                m1[i] = v
            }
        }
        // Jika ada orang di frame -> pakai bentuk orang (otomatis, tanpa titik)
        if (personValid && personCoverage in 0.03f..0.92f) {
            for (i in 0 until n) {
                val t = ((person[i] - 0.35f) / 0.3f).coerceIn(0f, 1f)
                m1[i] = t * t * (3f - 2f * t)
            }
        }
        // lebarkan 1 sel supaya tepi benda ikut tajam
        for (y in 0 until ah) for (x in 0 until aw) {
            var mx = 0f
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until aw && yy in 0 until ah) mx = max(mx, m1[yy * aw + xx])
            }
            m2[y * aw + x] = mx
        }
        // haluskan 3x3
        for (y in 0 until ah) for (x in 0 until aw) {
            var s = 0f; var cnt = 0
            for (dy in -1..1) for (dx in -1..1) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until aw && yy in 0 until ah) { s += m2[yy * aw + xx]; cnt++ }
            }
            m1[y * aw + x] = s / cnt
        }
        val mb = maskBytes ?: return
        for (i in 0 until n) {
            var v = m1[i]
            if (prevValid) v = prev[i] * 0.35f + v * 0.65f
            prev[i] = v
            mb.put(i, (v.coerceIn(0f, 1f) * 255f).roundToInt().toByte())
        }
        prevValid = true
    }

    // ------------------------------------------------------------------ GL setup

    private fun ensureGl() {
        if (eglContext != EGL14.EGL_NO_CONTEXT) return
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(eglDisplay, ver, 0, ver, 1)
        val attr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE,
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        EGL14.eglChooseConfig(eglDisplay, attr, 0, cfgs, 0, 1, num, 0)
        eglConfig = cfgs[0]
        eglContext = EGL14.eglCreateContext(
            eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            eglDisplay, eglConfig,
            intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
        )
        EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)

        program = buildProgram(VERTEX, FRAGMENT)
        aPosition = GLES20.glGetAttribLocation(program, "aPosition")
        uTex = GLES20.glGetUniformLocation(program, "uTex")
        uMask = GLES20.glGetUniformLocation(program, "uMask")
        uMaskPrev = GLES20.glGetUniformLocation(program, "uMaskPrev")
        uBlur = GLES20.glGetUniformLocation(program, "uBlur")
        uMode = GLES20.glGetUniformLocation(program, "uMode")
        uTexel = GLES20.glGetUniformLocation(program, "uTexel")
        uBlurR = GLES20.glGetUniformLocation(program, "uBlurR")
        uMaskMix = GLES20.glGetUniformLocation(program, "uMaskMix")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uAspect = GLES20.glGetUniformLocation(program, "uAspect")
        uCinematic = GLES20.glGetUniformLocation(program, "uCinematic")
        uStrength = GLES20.glGetUniformLocation(program, "uStrength")
        uStabShift = GLES20.glGetUniformLocation(program, "uStabShift")
        uRot = GLES20.glGetUniformLocation(program, "uRot")
        uStabZoom = GLES20.glGetUniformLocation(program, "uStabZoom")

        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        vertexBuf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().also { it.put(quad); it.position(0) }

        // dua tekstur mask 1x1 (putih = semua tajam); dipakai bergantian untuk cross-fade
        val mt = IntArray(2)
        GLES20.glGenTextures(2, mt, 0)
        maskTexA = mt[0]
        maskTexB = mt[1]
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        val one = ByteBuffer.allocateDirect(1).order(ByteOrder.nativeOrder())
        one.put(0, 255.toByte())
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        for (t in mt) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, 1, 1, 0, GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, one)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src)
            GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES20.glGetShaderInfoLog(s)
                GLES20.glDeleteShader(s)
                throw RuntimeException("Shader gagal: $log")
            }
            return s
        }
        val v = compile(GLES20.GL_VERTEX_SHADER, vs)
        val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, v)
        GLES20.glAttachShader(p, f)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("Link gagal: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    fun release() {
        released = true
        handler.post {
            try {
                for ((o, es) in outputs) { EGL14.eglDestroySurface(eglDisplay, es); o.close() }
                outputs.clear()
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    EGL14.eglDestroySurface(eglDisplay, pbuffer)
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                    eglContext = EGL14.EGL_NO_CONTEXT
                }
            } catch (t: Throwable) {
                Log.e(TAG, "release", t)
            }
            try { segmenter?.close() } catch (_: Throwable) {}
            segmenter = null
            thread.quitSafely()
        }
    }

    companion object {
        private const val VERTEX = """
            attribute vec4 aPosition;
            varying vec2 vUv;
            void main() {
                gl_Position = aPosition;
                vUv = aPosition.xy * 0.5 + 0.5;
            }
        """

        private const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying vec2 vUv;
            uniform samplerExternalOES uTex;
            uniform sampler2D uMask;
            uniform sampler2D uMaskPrev;
            uniform sampler2D uBlur;
            uniform float uMaskMix;
            uniform float uMode;       // 0 = gambar akhir, 1 = turunkan resolusi, 2 = blur di gambar kecil
            uniform vec2 uTexel;
            uniform float uBlurR;
            uniform mat4 uTexMatrix;
            uniform float uAspect;
            uniform float uCinematic;
            uniform float uStrength;
            uniform vec2 uStabShift;
            uniform vec2 uRot;
            uniform float uStabZoom;

            vec3 samp(vec2 uv) {
                vec2 t = (uTexMatrix * vec4(clamp(uv, 0.0, 1.0), 0.0, 1.0)).xy;
                return texture2D(uTex, t).rgb;
            }

            // posisi di layar -> posisi di frame kamera (setelah koreksi stabilizer)
            vec2 toRaw(vec2 uv) {
                vec2 p = uv - 0.5 - uStabShift;
                p.x *= uAspect;
                p = vec2(uRot.x * p.x + uRot.y * p.y, -uRot.y * p.x + uRot.x * p.y);
                p.x /= uAspect;
                return p / uStabZoom + 0.5;
            }

            void main() {
                vec2 uv0 = toRaw(vUv);

                if (uMode > 1.5) {
                    // blur piringan di gambar kecil; sampel di subjek diabaikan => tanpa halo
                    vec3 sum = vec3(0.0);
                    float ws = 0.0;
                    for (int i = 0; i < 12; i++) {
                        float fi = float(i) + 0.5;
                        float rr = sqrt(fi / 12.0);
                        float a = fi * 2.39996323;
                        vec2 su = clamp(vUv + vec2(cos(a) / uAspect, sin(a)) * rr * uBlurR, 0.0, 1.0);
                        float ms = texture2D(uMask, clamp(toRaw(su), 0.0, 1.0)).r;
                        vec3 c = texture2D(uBlur, su).rgb;
                        float l = dot(c, vec3(0.299, 0.587, 0.114));
                        float w = (1.0 + 2.0 * l * l * l * l) * (1.0 - 0.9 * ms) + 0.002;
                        sum += c * w;
                        ws += w;
                    }
                    gl_FragColor = vec4(sum / ws, 1.0);
                    return;
                }
                if (uMode > 0.5) {
                    vec2 d = uTexel * 0.5 / uStabZoom;
                    vec3 c = samp(uv0 + vec2(-d.x, -d.y)) + samp(uv0 + vec2(d.x, -d.y))
                           + samp(uv0 + vec2(-d.x, d.y)) + samp(uv0 + vec2(d.x, d.y));
                    gl_FragColor = vec4(c * 0.25, 1.0);
                    return;
                }

                vec3 col = samp(uv0);
                if (uCinematic > 0.5) {
                    float m = mix(texture2D(uMaskPrev, uv0).r, texture2D(uMask, uv0).r, uMaskMix);
                    float k = 1.0 - m;
                    k = k * k * (3.0 - 2.0 * k);
                    col = mix(col, texture2D(uBlur, vUv).rgb, k);
                }
                gl_FragColor = vec4(col, 1.0);
            }
        """
    }
}

/** Efek CameraX yang memasang [CinematicProcessor]. */
class CinematicEffect(processor: CinematicProcessor, targets: Int) :
    CameraEffect(targets, processor.executor, processor, { t: Throwable -> Log.e("CinematicEffect", "error", t) })
