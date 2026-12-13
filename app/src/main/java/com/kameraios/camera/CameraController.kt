package com.kameraios.camera

import android.Manifest
import android.animation.ValueAnimator
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import android.provider.MediaStore
import android.view.Surface
import android.view.animation.DecelerateInterpolator
import android.util.Rational
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraEffect
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageCapture
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ViewPort
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.kameraios.media.MediaRepo
import com.kameraios.stab.GyroRecorder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class StabMode(val label: String) {
    OFF("Mati"),
    AUTO("Auto"),   // stabilizer hardware (EIS/preview stabilization) langsung di kamera
    PRO("Pro"),     // tanpa EIS, gyro direkam -> bisa distabilkan ulang di Galeri (lebih halus)
}

enum class CaptureMode { PHOTO, VIDEO }

class CameraController(private val context: Context) {

    val processor = CinematicProcessor()
    private val gyro = GyroRecorder(context)
    private val mainExecutor = ContextCompat.getMainExecutor(context)

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var owner: LifecycleOwner? = null
    private var previewView: PreviewView? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var rec: Recording? = null

    private var tanHalfH = 0.55f
    private var tanHalfV = 0.75f
    private var tsRealtime = true
    private var recStab = StabMode.OFF
    private var recName = ""
    private var recZoom = 1f

    // Ukuran area preview di layar (px) -> rasio capture mengikuti layar tiap HP
    private var viewW = 9
    private var viewH = 16

    // ---- state untuk UI ----
    var mode by mutableStateOf(CaptureMode.VIDEO); private set
    var stab by mutableStateOf(StabMode.PRO); private set
    var cinematic by mutableStateOf(false); private set
    var blur by mutableFloatStateOf(0.7f); private set
    var backLens by mutableStateOf(true); private set
    var isRecording by mutableStateOf(false); private set
    var seconds by mutableIntStateOf(0); private set
    var zoom by mutableFloatStateOf(1f); private set
    var minZoom by mutableFloatStateOf(1f); private set
    var maxZoom by mutableFloatStateOf(1f); private set
    var focusRing by mutableStateOf<Offset?>(null)
    var focusUiX by mutableFloatStateOf(0.5f); private set
    var focusUiY by mutableFloatStateOf(0.5f); private set
    var message by mutableStateOf<String?>(null)
    var mediaVersion by mutableIntStateOf(0); private set
    var autoStabSupported by mutableStateOf(true); private set

    // ------------------------------------------------------------------ bind

    fun setViewSize(w: Int, h: Int) {
        if (w > 0 && h > 0) { viewW = w; viewH = h }
    }

    /** Dipanggil saat ukuran preview video berubah (mis. beda HP / rotasi) -> rasio rekam ikut layar. */
    fun updateViewSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || (w == viewW && h == viewH)) return
        viewW = w; viewH = h
        if (!isRecording && provider != null && mode == CaptureMode.VIDEO) rebind()
    }

    fun bind(owner: LifecycleOwner, view: PreviewView) {
        this.owner = owner
        this.previewView = view
        val f = ProcessCameraProvider.getInstance(context)
        f.addListener({
            provider = f.get()
            rebind()
        }, mainExecutor)
    }

    fun unbind() {
        provider?.unbindAll()
        camera = null
    }

    fun release() {
        unbind()
        processor.release()
    }

    @androidx.annotation.OptIn(ExperimentalCamera2Interop::class)
    private fun rebind() {
        val p = provider ?: return
        val o = owner ?: return
        val view = previewView ?: return
        p.unbindAll()

        val selector = if (backLens) CameraSelector.DEFAULT_BACK_CAMERA else CameraSelector.DEFAULT_FRONT_CAMERA
        val info = selector.filter(p.availableCameraInfos).firstOrNull()
        if (info == null) {
            message = "Kamera tidak ditemukan"
            return
        }

        // Info lensa untuk stabilizer galeri (FOV) + sumber jam kamera
        try {
            val c2 = Camera2CameraInfo.from(info)
            val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val size = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (focal != null && size != null && focal > 0f) {
                // Video 9:16 dipotong dari sensor 4:3: sumbu vertikal (portrait) = sisi panjang sensor
                tanHalfV = size.width / (2f * focal)
                tanHalfH = tanHalfV * viewW.toFloat() / viewH.toFloat()
            }
            tsRealtime = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        } catch (_: Exception) {
        }

        val previewB = Preview.Builder()
        val useCases = UseCaseGroup.Builder()
        val targets: Int

        if (mode == CaptureMode.VIDEO) {
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(Quality.FHD, FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)),
                )
                .build()
            val vcB = VideoCapture.Builder(recorder)

            var autoOk = false
            try {
                val vidOk = Recorder.getVideoCapabilities(info).isStabilizationSupported
                val preOk = Preview.getPreviewCapabilities(info).isStabilizationSupported
                autoOk = vidOk || preOk
                if (stab == StabMode.AUTO) {
                    if (vidOk) vcB.setVideoStabilizationEnabled(true)
                    if (preOk) previewB.setPreviewStabilizationEnabled(true)
                }
            } catch (_: Throwable) {
            }
            autoStabSupported = autoOk

            val vc = vcB.build()
            videoCapture = vc
            imageCapture = null
            val preview = previewB.build().also { it.setSurfaceProvider(view.surfaceProvider) }
            useCases.addUseCase(preview).addUseCase(vc)
            useCases.setViewPort(ViewPort.Builder(Rational(viewW, viewH), Surface.ROTATION_0).build())
            targets = CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
        } else {
            val ic = ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build()
            imageCapture = ic
            videoCapture = null
            val preview = previewB.build().also { it.setSurfaceProvider(view.surfaceProvider) }
            useCases.addUseCase(preview).addUseCase(ic)
            useCases.setViewPort(ViewPort.Builder(Rational(3, 4), Surface.ROTATION_0).build())
            targets = 0
        }
        // Mode foto: preview langsung dari kamera (tanpa jalur GPU) supaya ringan
        if (targets != 0) useCases.addEffect(CinematicEffect(processor, targets))

        try {
            val cam = p.bindToLifecycle(o, selector, useCases.build())
            camera = cam
            cam.cameraInfo.zoomState.removeObservers(o)
            cam.cameraInfo.zoomState.observe(o) { zs ->
                minZoom = zs.minZoomRatio
                maxZoom = zs.maxZoomRatio
                zoom = zs.zoomRatio
            }
        } catch (e: Exception) {
            message = "Gagal membuka kamera: ${e.message}"
        }
        processor.cinematic = cinematic && mode == CaptureMode.VIDEO
        processor.strength = blur
    }

    // ------------------------------------------------------------------ pengaturan

    fun changeMode(m: CaptureMode) {
        if (isRecording || m == mode) return
        mode = m
        rebind()
    }

    fun changeStab(s: StabMode) {
        if (isRecording || s == stab) return
        stab = s
        rebind()
    }

    fun cycleStab() {
        changeStab(
            when (stab) {
                StabMode.OFF -> StabMode.AUTO
                StabMode.AUTO -> StabMode.PRO
                StabMode.PRO -> StabMode.OFF
            },
        )
    }

    fun toggleCinematic() {
        cinematic = !cinematic
        processor.cinematic = cinematic && mode == CaptureMode.VIDEO
    }

    fun changeBlur(v: Float) {
        blur = v
        processor.strength = v
    }

    fun flip() {
        if (isRecording) return
        backLens = !backLens
        rebind()
    }

    fun applyZoom(r: Float) {
        camera?.cameraControl?.setZoomRatio(r.coerceIn(minZoom, maxZoom))
    }

    fun tapFocus(x: Float, y: Float, w: Float, h: Float) {
        val view = previewView ?: return
        val pt = view.meteringPointFactory.createPoint(x, y)
        camera?.cameraControl?.startFocusAndMetering(
            FocusMeteringAction.Builder(pt, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(4, TimeUnit.SECONDS)
                .build(),
        )
        focusRing = Offset(x, y)
        rackFocusTo((x / w).coerceIn(0f, 1f), (1f - y / h).coerceIn(0f, 1f))
    }

    /** Pindah fokus halus (rack focus) ke titik baru. */
    private fun rackFocusTo(tx: Float, ty: Float) {
        val sx = processor.focusX
        val sy = processor.focusY
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 380
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val f = it.animatedValue as Float
                val nx = sx + (tx - sx) * f
                val ny = sy + (ty - sy) * f
                processor.focusX = nx
                processor.focusY = ny
                focusUiX = nx
                focusUiY = ny
            }
            start()
        }
    }

    // ------------------------------------------------------------------ foto

    fun takePhoto() {
        val ic = imageCapture ?: return
        val name = "IMG_" + stamp()
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/KameraIOS")
        }
        val opts = ImageCapture.OutputFileOptions.Builder(
            context.contentResolver, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv,
        ).build()
        ic.takePicture(opts, mainExecutor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                mediaVersion++
            }

            override fun onError(e: ImageCaptureException) {
                message = "Gagal menyimpan foto: ${e.message}"
            }
        })
    }

    // ------------------------------------------------------------------ video

    fun toggleRecord() {
        if (isRecording) {
            rec?.stop()
            return
        }
        val vc = videoCapture ?: return
        recName = "VID_" + stamp()
        recStab = stab
        recZoom = zoom
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, recName)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/KameraIOS")
        }
        val opts = MediaStoreOutputOptions.Builder(
            context.contentResolver, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
        ).setContentValues(cv).build()

        var pending = vc.output.prepareRecording(context, opts)
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            pending = pending.withAudioEnabled()
        }
        rec = pending.start(mainExecutor) { ev ->
            when (ev) {
                is VideoRecordEvent.Start -> {
                    isRecording = true
                    seconds = 0
                    if (recStab == StabMode.PRO && gyro.available) {
                        gyro.start()
                        processor.armFirstFrame()
                    }
                }

                is VideoRecordEvent.Status -> {
                    seconds = TimeUnit.NANOSECONDS.toSeconds(ev.recordingStats.recordedDurationNanos).toInt()
                }

                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    gyro.stop()
                    if (ev.hasError()) {
                        message = "Rekaman gagal (kode ${ev.error})"
                    } else {
                        saveGyroSidecar()
                        mediaVersion++
                    }
                    rec = null
                }

                else -> {}
            }
        }
    }

    private fun saveGyroSidecar() {
        if (recStab != StabMode.PRO || !gyro.available) return
        var t0 = processor.firstFrameTsNs
        if (t0 <= 0L) return
        if (!tsRealtime) t0 += SystemClock.elapsedRealtimeNanos() - System.nanoTime()
        val z = recZoom.coerceAtLeast(0.1f)
        val data = gyro.snapshot(t0, tanHalfH / z, tanHalfV / z)
        val file = MediaRepo.sidecar(context, recName)
        Thread { data.write(file) }.start()
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}
