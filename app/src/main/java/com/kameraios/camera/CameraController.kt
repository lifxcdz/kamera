package com.kameraios.camera

import android.Manifest
import android.animation.ValueAnimator
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.os.Handler
import android.os.Looper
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
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
import com.kameraios.stab.GyroData
import com.kameraios.stab.LiveStabilizer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class StabMode(val label: String) {
    OFF("Mati"),
    AUTO("Auto"),   // stabilizer bawaan HP; jika tidak ada, otomatis pakai stabilizer gyro
    PRO("Pro"),     // stabilizer gyro live (kuat), masuk ke preview & video
}

enum class CaptureMode { VIDEO, PHOTO, AI }

enum class FlashMode(val label: String) { OFF("Mati"), AUTO("Auto"), ON("Nyala") }

enum class VideoQ(val label: String, val quality: Quality) {
    HD("HD", Quality.HD),
    FHD("FHD", Quality.FHD),
    UHD("4K", Quality.UHD),
}

class CameraController(private val context: Context) {

    val processor = CinematicProcessor()
    private val liveStab = LiveStabilizer(context)
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val handler = Handler(Looper.getMainLooper())

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var owner: LifecycleOwner? = null
    private var previewView: PreviewView? = null
    private var imageCapture: ImageCapture? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var liveVideo: VideoCapture<Recorder>? = null
    private var rec: Recording? = null
    private var liveRec: Recording? = null

    private var tanHalfH = 0.55f
    private var tanHalfV = 0.75f
    private var tsRealtime = true

    // Ukuran area preview di layar (px) -> rasio rekaman mengikuti layar tiap HP
    private var viewW = 9
    private var viewH = 16

    // ---- state untuk UI ----
    var mode by mutableStateOf(CaptureMode.PHOTO); private set
    var stab by mutableStateOf(StabMode.PRO); private set
    var cinematic by mutableStateOf(false); private set
    var blur by mutableFloatStateOf(0.5f); private set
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

    var flash by mutableStateOf(FlashMode.OFF); private set
    var hasFlash by mutableStateOf(false); private set
    var live by mutableStateOf(false); private set
    var grid by mutableStateOf(false); private set
    var timer by mutableIntStateOf(0); private set
    var countdown by mutableIntStateOf(0); private set
    var videoQ by mutableStateOf(VideoQ.FHD); private set
    var evIndex by mutableIntStateOf(0); private set
    var evMin by mutableIntStateOf(0); private set
    var evMax by mutableIntStateOf(0); private set
    var evStep by mutableFloatStateOf(1f); private set
    var busy by mutableStateOf<String?>(null); private set
    var invertStab by mutableStateOf(false); private set
    private var busyToken = 0

    // ------------------------------------------------------------------ bind

    fun setViewSize(w: Int, h: Int) {
        if (w > 0 && h > 0) { viewW = w; viewH = h }
    }

    /** Dipanggil saat ukuran layar berubah -> rasio rekam video ikut layar. */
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
        liveStab.stop()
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
        hasFlash = try { info.hasFlashUnit() } catch (_: Throwable) { false }
        if (!hasFlash) flash = FlashMode.OFF

        // Info lensa untuk stabilizer (FOV) + sumber jam kamera
        try {
            val c2 = Camera2CameraInfo.from(info)
            val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val size = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            if (focal != null && size != null && focal > 0f) {
                tanHalfV = size.width / (2f * focal)
                tanHalfH = tanHalfV * viewW.toFloat() / viewH.toFloat()
            }
            tsRealtime = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        } catch (_: Exception) {
        }

        val video = mode == CaptureMode.VIDEO
        val previewB = Preview.Builder()
        val useCases = UseCaseGroup.Builder()
        var effectTargets = 0
        var hwStab = false

        if (video) {
            val q = videoQ.quality
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.from(q, FallbackStrategy.lowerQualityOrHigherThan(q)))
                .build()
            val vcB = VideoCapture.Builder(recorder)

            var autoOk = false
            try {
                val vidOk = Recorder.getVideoCapabilities(info).isStabilizationSupported
                val preOk = Preview.getPreviewCapabilities(info).isStabilizationSupported
                autoOk = vidOk || preOk
                if (stab == StabMode.AUTO && autoOk) {
                    if (vidOk) vcB.setVideoStabilizationEnabled(true)
                    if (preOk) previewB.setPreviewStabilizationEnabled(true)
                    hwStab = true
                }
            } catch (_: Throwable) {
            }
            autoStabSupported = autoOk

            val vc = vcB.build()
            videoCapture = vc
            imageCapture = null
            liveVideo = null
            val preview = previewB.build().also { it.setSurfaceProvider(view.surfaceProvider) }
            useCases.addUseCase(preview).addUseCase(vc)
            useCases.setViewPort(ViewPort.Builder(Rational(viewW, viewH), Surface.ROTATION_0).build())
            effectTargets = CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE
        } else {
            val withLive = mode == CaptureMode.PHOTO && live
            val ic = ImageCapture.Builder()
                .setCaptureMode(
                    if (withLive || mode == CaptureMode.AI) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                    else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY,
                )
                .setFlashMode(flashToCx())
                .build()
            imageCapture = ic
            videoCapture = null
            val preview = previewB.build().also { it.setSurfaceProvider(view.surfaceProvider) }
            useCases.addUseCase(preview).addUseCase(ic)
            if (withLive) {
                val rq = Quality.HD
                val recorder = Recorder.Builder()
                    .setQualitySelector(QualitySelector.from(rq, FallbackStrategy.lowerQualityOrHigherThan(rq)))
                    .build()
                val lv = VideoCapture.withOutput(recorder)
                liveVideo = lv
                useCases.addUseCase(lv)
            } else {
                liveVideo = null
            }
            useCases.setViewPort(ViewPort.Builder(Rational(3, 4), Surface.ROTATION_0).build())
        }
        // Mode foto: preview langsung dari kamera (tanpa jalur GPU) supaya ringan
        if (effectTargets != 0) useCases.addEffect(CinematicEffect(processor, effectTargets))

        // Stabilizer gyro live (pengganti stabilizer bawaan bila tidak didukung).
        // Gyro juga direkam selama video supaya stabilizer di galeri bisa memperhalus lagi.
        val liveOn = video && stab != StabMode.OFF && !hwStab && liveStab.available
        val strong = stab == StabMode.PRO
        val crop = if (strong) 0.16f else 0.12f
        liveStab.configure(
            tanHalfH, tanHalfV, !backLens,
            tauSec = if (strong) 0.8f else 0.35f,
            cropZoom = crop,
        )
        liveStab.invert = invertStab
        liveStab.applying = liveOn
        processor.stab = if (liveOn) liveStab else null
        processor.stabZoom = if (liveOn) 1f + crop else 1f
        processor.tsRealtime = tsRealtime
        if (video && liveStab.available) liveStab.start() else liveStab.stop()
        if (video && stab == StabMode.AUTO && !autoStabSupported && liveStab.available) {
            message = "Stabil bawaan HP tidak ada, memakai stabil gyro"
        }
        if (video && stab != StabMode.OFF && !liveStab.available && !hwStab) {
            message = "HP ini tidak punya gyroscope, stabil tidak tersedia"
        }

        try {
            val cam = p.bindToLifecycle(o, selector, useCases.build())
            camera = cam
            cam.cameraInfo.zoomState.removeObservers(o)
            cam.cameraInfo.zoomState.observe(o) { zs ->
                minZoom = zs.minZoomRatio
                maxZoom = zs.maxZoomRatio
                zoom = zs.zoomRatio
            }
            val es = cam.cameraInfo.exposureState
            if (es.isExposureCompensationSupported) {
                evMin = es.exposureCompensationRange.lower
                evMax = es.exposureCompensationRange.upper
                evStep = es.exposureCompensationStep.toFloat()
                evIndex = evIndex.coerceIn(evMin, evMax)
                cam.cameraControl.setExposureCompensationIndex(evIndex)
            } else {
                evMin = 0; evMax = 0; evIndex = 0
            }
            if (hasFlash) cam.cameraControl.enableTorch(video && flash == FlashMode.ON)
        } catch (e: Exception) {
            message = "Gagal membuka kamera: ${e.message}"
        }
        processor.cinematic = cinematic && video
        processor.strength = blur
    }

    // ------------------------------------------------------------------ pengaturan

    fun changeMode(m: CaptureMode) {
        if (isRecording || busy != null || m == mode) return
        mode = m
        if (m == CaptureMode.VIDEO && flash == FlashMode.AUTO) flash = FlashMode.OFF
        rebind()
    }

    fun changeStab(s: StabMode) {
        if (isRecording || s == stab) return
        stab = s
        if (mode == CaptureMode.VIDEO) rebind()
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
        if (cinematic) message = "Sinematik: orang tetap tajam, latar di-blur otomatis"
    }

    fun changeBlur(v: Float) {
        blur = v
        processor.strength = v
    }

    fun flip() {
        if (isRecording || busy != null) return
        backLens = !backLens
        rebind()
    }

    fun applyZoom(r: Float) {
        camera?.cameraControl?.setZoomRatio(r.coerceIn(minZoom, maxZoom))
    }

    fun pinchZoom(scale: Float) {
        applyZoom(zoom * scale)
    }

    private fun flashToCx(): Int {
        if (!hasFlash) return ImageCapture.FLASH_MODE_OFF
        return when (flash) {
            FlashMode.OFF -> ImageCapture.FLASH_MODE_OFF
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON
        }
    }

    fun cycleFlash() {
        if (!hasFlash) {
            message = if (backLens) "Flash tidak tersedia" else "Kamera depan tidak punya flash"
            return
        }
        flash = if (mode == CaptureMode.VIDEO) {
            if (flash == FlashMode.ON) FlashMode.OFF else FlashMode.ON
        } else {
            when (flash) {
                FlashMode.OFF -> FlashMode.AUTO
                FlashMode.AUTO -> FlashMode.ON
                FlashMode.ON -> FlashMode.OFF
            }
        }
        imageCapture?.flashMode = flashToCx()
        camera?.cameraControl?.enableTorch(mode == CaptureMode.VIDEO && flash == FlashMode.ON)
    }

    fun toggleLive() {
        if (isRecording || busy != null) return
        live = !live
        message = if (live) "Live aktif: klip 2,5 detik direkam setelah foto" else null
        if (mode == CaptureMode.PHOTO) rebind()
    }

    fun toggleGrid() { grid = !grid }

    /** Jika koreksi stabil terasa terbalik di HP ini. */
    fun toggleInvertStab() {
        invertStab = !invertStab
        liveStab.invert = invertStab
    }

    fun chooseTimer(v: Int) { timer = v }

    fun chooseVideoQ(q: VideoQ) {
        if (isRecording || q == videoQ) return
        videoQ = q
        if (mode == CaptureMode.VIDEO) rebind()
    }

    fun setEv(index: Int) {
        evIndex = index.coerceIn(evMin, evMax)
        camera?.cameraControl?.setExposureCompensationIndex(evIndex)
    }

    // ------------------------------------------------------------------ fokus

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

    // ------------------------------------------------------------------ tombol rana + timer

    private var pendingAction: (() -> Unit)? = null
    private val tick = object : Runnable {
        override fun run() {
            countdown -= 1
            if (countdown <= 0) {
                countdown = 0
                val a = pendingAction
                pendingAction = null
                a?.invoke()
            } else {
                handler.postDelayed(this, 1000)
            }
        }
    }

    fun onShutter() {
        if (busy != null) return
        if (countdown > 0) {
            handler.removeCallbacks(tick)
            countdown = 0
            pendingAction = null
            return
        }
        if (mode == CaptureMode.VIDEO && isRecording) {
            toggleRecord()
            return
        }
        val action: () -> Unit = { if (mode == CaptureMode.VIDEO) toggleRecord() else takePhoto() }
        if (timer <= 0) {
            action()
        } else {
            countdown = timer
            pendingAction = action
            handler.postDelayed(tick, 1000)
        }
    }

    // ------------------------------------------------------------------ foto

    private fun takePhoto() {
        val ic = imageCapture ?: return
        val stampStr = stamp()
        if (mode == CaptureMode.AI) {
            takeAi(ic, stampStr)
            return
        }
        val name = "IMG_$stampStr"
        if (live && liveVideo != null) startLiveClip(name)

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

    /** Mode AI: ambil foto -> tingkatkan kualitas (HD, HDR, tajam) -> simpan. */
    private fun takeAi(ic: ImageCapture, stampStr: String) {
        val tmp = File(context.cacheDir, "ai_in_${System.currentTimeMillis()}.jpg")
        val token = ++busyToken
        busy = "Mengambil foto…"
        handler.postDelayed({
            if (busy != null && busyToken == token) {
                busy = null
                message = "Proses AI terlalu lama, dibatalkan"
            }
        }, 60000)
        ic.takePicture(
            ImageCapture.OutputFileOptions.Builder(tmp).build(),
            mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    busy = "Memproses AI…"
                    Thread {
                        var ok = false
                        try {
                            ok = AiEnhancer.processAndSave(context, tmp, "IMG_${stampStr}_AI") { st ->
                                mainExecutor.execute { if (busyToken == token && busy != null) busy = st }
                            }
                        } catch (_: Throwable) {
                        }
                        tmp.delete()
                        mainExecutor.execute {
                            if (busyToken == token) {
                                busy = null
                                if (ok) mediaVersion++ else message = "Gagal memproses foto AI"
                            }
                        }
                    }.start()
                }

                override fun onError(e: ImageCaptureException) {
                    busyToken++
                    busy = null
                    message = "Gagal mengambil foto: ${e.message}"
                }
            },
        )
    }

    /** Foto Live: klip singkat disimpan berdampingan dengan foto (nama berakhiran _LIVE). */
    private fun startLiveClip(photoName: String) {
        val vc = liveVideo ?: return
        if (liveRec != null) return
        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${photoName}_LIVE")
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
        liveRec = pending.start(mainExecutor) { ev ->
            if (ev is VideoRecordEvent.Finalize) {
                liveRec = null
                if (!ev.hasError()) mediaVersion++
            }
        }
        handler.postDelayed({ liveRec?.stop() }, 2500)
    }

    // ------------------------------------------------------------------ video

    private fun toggleRecord() {
        if (isRecording) {
            rec?.stop()
            return
        }
        val vc = videoCapture ?: return
        val recName = "VID_" + stamp()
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
                    processor.firstTsNs = 0L
                    processor.armFirst = true
                    liveStab.beginLog()
                }

                is VideoRecordEvent.Status -> {
                    seconds = TimeUnit.NANOSECONDS.toSeconds(ev.recordingStats.recordedDurationNanos).toInt()
                }

                is VideoRecordEvent.Finalize -> {
                    isRecording = false
                    val log = liveStab.endLog()
                    if (ev.hasError()) {
                        message = "Rekaman gagal (kode ${ev.error})"
                    } else {
                        // sidecar gyro -> dipakai fitur Stabilkan video di galeri
                        val t0 = processor.firstTsNs
                        if (log != null && t0 > 0L) {
                            try {
                                GyroData(t0, tanHalfH, tanHalfV, log.t, log.x, log.y, log.z)
                                    .write(MediaRepo.sidecar(context, recName))
                            } catch (_: Exception) {
                            }
                        }
                        mediaVersion++
                    }
                    rec = null
                }

                else -> {}
            }
        }
    }

    private fun stamp(): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
}
