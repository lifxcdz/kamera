package com.kameraios.ui

import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.Effect
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import com.kameraios.media.MediaItem
import com.kameraios.media.MediaRepo
import com.kameraios.stab.GyroData
import com.kameraios.stab.GyroStabilizer
import com.kameraios.stab.StabEffect
import com.kameraios.stab.StabExporter

@Composable
fun rememberLoader(): ImageLoader {
    val ctx = LocalContext.current
    return remember { ImageLoader.Builder(ctx).components { add(VideoFrameDecoder.Factory()) }.build() }
}

private fun fmt(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

// ============================================================ grid galeri

@Composable
fun GalleryScreen(
    items: List<MediaItem>,
    loader: ImageLoader,
    onOpen: (Int) -> Unit,
    onBack: () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(Color.Black)) {
        GlassPanel(
            modifier = Modifier.statusBarsPadding().padding(12.dp).fillMaxWidth(),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(40.dp).liquidPress(onBack), contentAlignment = Alignment.Center) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali", tint = Color.White)
                }
                Text(
                    "Galeri", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 8.dp),
                )
            }
        }
        if (items.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("Belum ada foto/video", color = Color.White.copy(alpha = 0.7f))
            }
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize().navigationBarsPadding(),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                itemsIndexed(items) { i, it ->
                    Box(Modifier.aspectRatio(1f).clickable { onOpen(i) }) {
                        AsyncImage(
                            model = it.uri, imageLoader = loader, contentDescription = null,
                            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                        )
                        if (it.isVideo) {
                            Text(
                                if (it.name.contains("_LIVE")) "LIVE" else fmt(it.durationMs), color = Color.White, fontSize = 11.sp,
                                modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp)
                                    .clip(CircleShape).background(Color(0x99000000))
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

// ============================================================ penampil + stabilizer

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
fun ViewerScreen(
    items: List<MediaItem>,
    start: Int,
    loader: ImageLoader,
    onClose: () -> Unit,
    onChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onClose() }
        return
    }
    val pager = rememberPagerState(initialPage = start.coerceIn(0, items.lastIndex)) { items.size }
    val item = items[pager.currentPage.coerceIn(0, items.lastIndex)]

    // ---- state stabilizer untuk item aktif ----
    val data = remember(item.uri) { if (item.isVideo) GyroData.read(MediaRepo.sidecar(ctx, item.name)) else null }
    val size = remember(item.uri) { if (item.isVideo) MediaRepo.videoSize(ctx, item.uri) else null }
    var stabOn by remember(item.uri) { mutableStateOf(false) }
    var strengthUi by remember(item.uri) { mutableFloatStateOf(0.6f) }
    var strength by remember(item.uri) { mutableFloatStateOf(0.6f) }
    var syncUi by remember(item.uri) { mutableFloatStateOf(0f) }
    var sync by remember(item.uri) { mutableFloatStateOf(0f) }
    var advanced by remember(item.uri) { mutableStateOf(false) }
    var progress by remember(item.uri) { mutableStateOf<Float?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }

    val aspect = size?.let { it.first.toFloat() / it.second } ?: (9f / 16f)
    val stabilizer = remember(data, strength, sync, aspect) {
        data?.let { GyroStabilizer(it, aspect, smoothSec = 0.5f + 1.5f * strength, syncOffsetMs = sync) }
    }
    val effect: Effect? = if (stabOn && stabilizer != null) StabEffect(stabilizer) else null

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(
            state = pager,
            modifier = Modifier.fillMaxSize(),
            userScrollEnabled = progress == null,
        ) { page ->
            val it = items[page]
            if (page == pager.currentPage && it.isVideo) {
                VideoPlayer(it, effect)
            } else {
                AsyncImage(
                    model = it.uri, imageLoader = loader, contentDescription = null,
                    contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize(),
                )
            }
        }

        // tombol kembali
        Box(
            Modifier.statusBarsPadding().padding(12.dp).size(44.dp).liquidPress(onClose)
                .clip(CircleShape).background(Color(0x55000000)),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Kembali", tint = Color.White) }

        // panel bawah
        GlassPanel(
            modifier = Modifier.align(Alignment.BottomCenter).navigationBarsPadding()
                .padding(12.dp).padding(bottom = if (item.isVideo) 52.dp else 0.dp).fillMaxWidth(),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (item.isVideo) {
                    if (stabilizer == null) {
                        Text(
                            "Stabilizer galeri tersedia untuk video yang direkam dengan versi kamera ini (butuh gyroscope).",
                            color = Color.White.copy(alpha = 0.8f), fontSize = 13.sp,
                        )
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Stabilkan video", color = Color.White, fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                            )
                            Switch(checked = stabOn, onCheckedChange = { stabOn = it }, enabled = progress == null)
                        }
                        if (stabOn) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("Kekuatan", color = Color.White.copy(alpha = 0.85f), fontSize = 12.sp)
                                Slider(
                                    value = strengthUi,
                                    onValueChange = { strengthUi = it },
                                    onValueChangeFinished = { strength = strengthUi },
                                    modifier = Modifier.weight(1f).padding(start = 10.dp),
                                    colors = glassSlider(),
                                )
                            }
                            if (advanced) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Sinkron ${syncUi.toInt()} ms", color = Color.White.copy(alpha = 0.85f),
                                        fontSize = 12.sp,
                                    )
                                    Slider(
                                        value = syncUi,
                                        onValueChange = { syncUi = it },
                                        onValueChangeFinished = { sync = syncUi },
                                        valueRange = -300f..300f,
                                        modifier = Modifier.weight(1f).padding(start = 10.dp),
                                        colors = glassSlider(),
                                    )
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassChip(
                                    if (progress != null) "Menyimpan…" else "Simpan hasil stabil",
                                    selected = true,
                                ) {
                                    if (progress == null && stabilizer != null) {
                                        progress = 0f
                                        StabExporter.export(
                                            ctx, item, stabilizer,
                                            onProgress = { p -> progress = p },
                                            onDone = { ok, err ->
                                                progress = null
                                                toast(ctx, if (ok) "Video stabil disimpan" else "Gagal: $err")
                                                if (ok) onChanged()
                                            },
                                        )
                                    }
                                }
                                GlassChip(if (advanced) "Sembunyikan" else "Lanjutan") { advanced = !advanced }
                            }
                            progress?.let {
                                LinearProgressIndicator(
                                    progress = { it }, modifier = Modifier.fillMaxWidth(),
                                    color = Color.White, trackColor = Color.White.copy(alpha = 0.25f),
                                )
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    Box(
                        Modifier.size(44.dp).liquidPress { if (progress == null) confirmDelete = true },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.Delete, "Hapus", tint = Color(0xFFFF6961)) }
                }
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Hapus ini?") },
            text = { Text(item.name) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    if (MediaRepo.delete(ctx, item)) onChanged() else toast(ctx, "Gagal menghapus")
                }) { Text("Hapus") }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Batal") } },
        )
    }
}

@Composable
private fun glassSlider() = SliderDefaults.colors(
    thumbColor = Color.White,
    activeTrackColor = Color.White,
    inactiveTrackColor = Color.White.copy(alpha = 0.3f),
)

@androidx.annotation.OptIn(UnstableApi::class)
@Composable
private fun VideoPlayer(item: MediaItem, effect: Effect?) {
    val ctx = LocalContext.current
    val player = remember(item.uri) {
        ExoPlayer.Builder(ctx).build().apply {
            setMediaItem(ExoItem.fromUri(item.uri))
            repeatMode = Player.REPEAT_MODE_ONE
            prepare()
            playWhenReady = true
        }
    }
    LaunchedEffect(player, effect) {
        player.setVideoEffects(if (effect != null) listOf(effect) else emptyList())
    }
    androidx.compose.runtime.DisposableEffect(player) { onDispose { player.release() } }
    AndroidView(
        factory = { c -> PlayerView(c).apply { this.player = player; useController = true } },
        modifier = Modifier.fillMaxSize(),
    )
}

private fun toast(ctx: Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()
