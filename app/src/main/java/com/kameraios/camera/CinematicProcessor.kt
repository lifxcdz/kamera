package com.kameraios.camera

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
import android.util.Log
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Executor

private const val TAG = "CinematicProcessor"
private const val EGL_RECORDABLE_ANDROID = 0x3142
private const val MAX_GLASS = 3

/**
 * Satu jalur GPU untuk Preview + Video:
 *  - Blur sinematik: area di sekitar titik fokus tajam, sisanya blur bokeh (ala mode Sinematik iPhone).
 *  - Backdrop Liquid Glass: panel UI di atas preview diberi blur frosted + pembiasan di tepinya
 *    (hanya untuk preview, TIDAK masuk ke file video).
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
    @Volatile var focusRadius = 0.13f    // dalam satuan tinggi frame
    @Volatile private var glass = FloatArray(0)   // 4 float per panel: x0,y0,x1,y1 (uv, y ke atas)
    @Volatile private var glassRad = 0.035f

    @Volatile var firstFrameTsNs = -1L
    @Volatile private var armed = false

    fun setGlass(rects: List<FloatArray>, radiusUv: Float) {
        val n = minOf(rects.size, MAX_GLASS)
        val a = FloatArray(n * 4)
        for (i in 0 until n) System.arraycopy(rects[i], 0, a, i * 4, 4)
        glass = a
        glassRad = radiusUv
    }

    /** Catat timestamp frame pertama setelah dipanggil (untuk sinkron gyro). */
    fun armFirstFrame() {
        firstFrameTsNs = -1L
        armed = true
    }

    // ---- state GL (hanya diakses di thread GL) ----
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglConfig: EGLConfig? = null
    private var pbuffer: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program = 0
    private var vertexBuf: FloatBuffer? = null

    private var uTex = 0; private var uTexMatrix = 0; private var uAspect = 0
    private var uCinematic = 0; private var uFocus = 0; private var uFocusRadius = 0
    private var uStrength = 0; private var uIsPreview = 0; private var uGlassCount = 0
    private var uGlass = 0; private var uGlassRad = 0; private var aPosition = 0

    private var oesTex = 0
    private var inputTexture: SurfaceTexture? = null
    private var inputSurface: Surface? = null
    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val texMatrix = FloatArray(16)
    private val outMatrix = FloatArray(16)
    private var released = false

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
            if (armed) { firstFrameTsNs = ts; armed = false }

            val snapshot = outputs.entries.toList()
            for ((output, es) in snapshot) {
                EGL14.eglMakeCurrent(eglDisplay, es, es, eglContext)
                output.updateTransformMatrix(outMatrix, texMatrix)
                val w = output.size.width
                val h = output.size.height
                val isPreview = (output.targets and CameraEffect.PREVIEW) != 0
                draw(w, h, isPreview)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, es, ts)
                EGL14.eglSwapBuffers(eglDisplay, es)
            }
            EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext)
        } catch (t: Throwable) {
            Log.e(TAG, "drawFrame gagal", t)
        }
    }

    private fun draw(w: Int, h: Int, isPreview: Boolean) {
        GLES20.glViewport(0, 0, w, h)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(uTex, 0)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, outMatrix, 0)
        GLES20.glUniform1f(uAspect, w.toFloat() / h.toFloat())
        GLES20.glUniform1f(uCinematic, if (cinematic) 1f else 0f)
        GLES20.glUniform2f(uFocus, focusX, focusY)
        GLES20.glUniform1f(uFocusRadius, focusRadius)
        GLES20.glUniform1f(uStrength, strength)
        GLES20.glUniform1f(uIsPreview, if (isPreview) 1f else 0f)

        val g = glass
        val count = if (isPreview) g.size / 4 else 0
        val padded = FloatArray(MAX_GLASS * 4)
        System.arraycopy(g, 0, padded, 0, minOf(g.size, padded.size))
        GLES20.glUniform1i(uGlassCount, count)
        GLES20.glUniform4fv(uGlass, MAX_GLASS, padded, 0)
        GLES20.glUniform1f(uGlassRad, glassRad)

        val vb = vertexBuf!!
        vb.position(0)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 8, vb)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
    }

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
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uAspect = GLES20.glGetUniformLocation(program, "uAspect")
        uCinematic = GLES20.glGetUniformLocation(program, "uCinematic")
        uFocus = GLES20.glGetUniformLocation(program, "uFocus")
        uFocusRadius = GLES20.glGetUniformLocation(program, "uFocusRadius")
        uStrength = GLES20.glGetUniformLocation(program, "uStrength")
        uIsPreview = GLES20.glGetUniformLocation(program, "uIsPreview")
        uGlassCount = GLES20.glGetUniformLocation(program, "uGlassCount")
        uGlass = GLES20.glGetUniformLocation(program, "uGlass")
        uGlassRad = GLES20.glGetUniformLocation(program, "uGlassRad")

        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        vertexBuf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().also { it.put(quad); it.position(0) }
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
            uniform mat4 uTexMatrix;
            uniform float uAspect;
            uniform float uCinematic;
            uniform vec2 uFocus;
            uniform float uFocusRadius;
            uniform float uStrength;
            uniform float uIsPreview;
            uniform int uGlassCount;
            uniform vec4 uGlass[3];
            uniform float uGlassRad;

            vec3 samp(vec2 uv) {
                vec2 t = (uTexMatrix * vec4(clamp(uv, 0.0, 1.0), 0.0, 1.0)).xy;
                return texture2D(uTex, t).rgb;
            }

            // Blur piringan (spiral) + bobot ekstra untuk area terang => efek bokeh
            vec3 blurDisc(vec2 uv, float r, float rot) {
                vec3 sum = vec3(0.0);
                float ws = 0.0;
                for (int i = 0; i < 24; i++) {
                    float fi = float(i) + 0.5;
                    float rr = sqrt(fi / 24.0);
                    float a = fi * 2.39996323 + rot;
                    vec2 o = vec2(cos(a) / uAspect, sin(a)) * rr * r;
                    vec3 c = samp(uv + o);
                    float l = dot(c, vec3(0.299, 0.587, 0.114));
                    float w = 1.0 + 3.0 * l * l * l * l;
                    sum += c * w;
                    ws += w;
                }
                return sum / ws;
            }

            // Jarak bertanda ke kotak rounded (uv, dikoreksi aspek)
            float sdBox(vec2 uv, vec4 r, float rad) {
                vec2 c = (r.xy + r.zw) * 0.5;
                vec2 h = (r.zw - r.xy) * 0.5;
                vec2 s = vec2(uAspect, 1.0);
                vec2 q = abs((uv - c) * s) - h * s + vec2(rad);
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - rad;
            }

            float noise(vec2 p) {
                return fract(52.9829189 * fract(dot(p, vec2(0.06711056, 0.00583715))));
            }

            void main() {
                vec3 col;
                float r = 0.0;
                if (uCinematic > 0.5) {
                    float dist = length((vUv - uFocus) * vec2(uAspect, 1.0));
                    float coc = smoothstep(uFocusRadius, uFocusRadius + 0.30, dist);
                    r = coc * uStrength * 0.022;
                }
                if (r < 0.0006) {
                    col = samp(vUv);
                } else {
                    col = blurDisc(vUv, r, 0.0);
                }

                if (uIsPreview > 0.5) {
                    for (int i = 0; i < 3; i++) {
                        if (i < uGlassCount) {
                            float d = sdBox(vUv, uGlass[i], uGlassRad);
                            if (d < 0.0) {
                                vec2 e = vec2(0.003, 0.0);
                                vec2 n = vec2(
                                    sdBox(vUv + e.xy, uGlass[i], uGlassRad) - sdBox(vUv - e.xy, uGlass[i], uGlassRad),
                                    sdBox(vUv + e.yx, uGlass[i], uGlassRad) - sdBox(vUv - e.yx, uGlass[i], uGlassRad));
                                n = n / (length(n) + 0.00001);
                                float rim = smoothstep(-0.04, 0.0, d);
                                vec2 uv2 = vUv - n * rim * 0.022;
                                vec3 b = blurDisc(uv2, 0.028, noise(gl_FragCoord.xy) * 6.2831853);
                                b = mix(b, vec3(1.0), 0.10);
                                b += rim * 0.07;
                                col = b;
                            }
                        }
                    }
                }
                gl_FragColor = vec4(col, 1.0);
            }
        """
    }
}

/** Efek CameraX yang memasang [CinematicProcessor]. */
class CinematicEffect(processor: CinematicProcessor, targets: Int) :
    CameraEffect(targets, processor.executor, processor, { t: Throwable -> Log.e("CinematicEffect", "error", t) })
