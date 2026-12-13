package com.kameraios.stab

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.kameraios.media.MediaItem as GalleryItem
import com.kameraios.media.MediaRepo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Ekspor video yang sudah distabilkan sebagai file baru (STAB_*.mp4). Panggil dari thread utama. */
@UnstableApi
object StabExporter {

    fun export(
        context: Context,
        item: GalleryItem,
        stabilizer: GyroStabilizer,
        onProgress: (Float) -> Unit,
        onDone: (ok: Boolean, error: String?) -> Unit,
    ) {
        val app = context.applicationContext
        val out = File(app.cacheDir, "stab_${System.currentTimeMillis()}.mp4")
        val effects = Effects(emptyList<AudioProcessor>(), listOf<Effect>(StabEffect(stabilizer)))
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(item.uri)).setEffects(effects).build()

        val main = Handler(Looper.getMainLooper())
        val holder = ProgressHolder()
        lateinit var transformer: Transformer
        val poll = object : Runnable {
            override fun run() {
                if (transformer.getProgress(holder) != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    onProgress(holder.progress / 100f)
                }
                main.postDelayed(this, 300)
            }
        }

        transformer = Transformer.Builder(app)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    main.removeCallbacks(poll)
                    Thread {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        val ok = MediaRepo.saveVideo(app, out, "STAB_$stamp")
                        out.delete()
                        main.post { onDone(ok, if (ok) null else "Gagal menyimpan hasil") }
                    }.start()
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException,
                ) {
                    main.removeCallbacks(poll)
                    out.delete()
                    onDone(false, exportException.message ?: "Ekspor gagal")
                }
            })
            .build()

        transformer.start(edited, out.absolutePath)
        main.post(poll)
    }
}
