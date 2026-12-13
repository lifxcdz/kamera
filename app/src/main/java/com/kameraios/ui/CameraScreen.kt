package com.kameraios.ui

import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.ImageLoader
import coil.compose.AsyncImage
import com.kameraios.camera.CameraController
import com.kameraios.camera.CaptureMode
import com.kameraios.camera.FlashMode
import com.kameraios.camera.StabMode
import com.kameraios.camera.VideoQ
import com.kameraios.media.MediaItem
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private val Yellow = Color(0xFFFFD60A)

@Composable
fun CameraScreen(
    ctl: CameraController,
    latest: MediaItem?,
    loader: ImageLoader,
    onOpenGallery: () -> Unit,
) {
    val owner = LocalLifecycleOwner.current
    val ctx = LocalContext.current
    val video = ctl.mode == CaptureMode.VIDEO
    var showSettings by remember { mutableStateOf(false) }

    val previewView = remember {
        PreviewView(ctx).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    val msg = ctl.message
    LaunchedEffect(msg) {
        if (msg != null) { delay(2800); ctl.message = null }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val wPx = constraints.maxWidth
        val hPx = constraints.maxHeight

        // Kamera dibuka dengan rasio sesuai layar HP ini
        LaunchedEffect(Unit) {
            ctl.setViewSize(wPx, hPx)
            ctl.bind(owner, previewView)
        }
        LaunchedEffect(wPx, hPx) { ctl.updateViewSize(wPx, hPx) }
        DisposableEffect(Unit) { onDispose { ctl.unbind() } }

        // ---------------- preview ----------------
        // Video: memenuhi seluruh layar. Foto/AI: 3:4 di bawah bilah atas.
        val previewMod = if (video) Modifier.fillMaxSize()
        else Modifier.statusBarsPadding().padding(top = 52.dp).fillMaxWidth().aspectRatio(3f / 4f)

        Box(previewMod.align(Alignment.TopCenter)) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

            // Cubit untuk zoom + ketuk untuk fokus
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoomChange, _ ->
                            if (zoomChange != 1f) ctl.pinchZoom(zoomChange)
                        }
                    }
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { o ->
                            ctl.tapFocus(o.x, o.y, size.width.toFloat(), size.height.toFloat())
                        })
                    },
            )

            val ring = ctl.focusRing
            LaunchedEffect(ring) {
                if (ring != null) { delay(1600); ctl.focusRing = null }
            }
            Canvas(Modifier.fillMaxSize()) {
                if (ctl.grid) {
                    val c = Color.White.copy(alpha = 0.35f)
                    val sw = 1.dp.toPx()
                    for (i in 1..2) {
                        drawLine(c, Offset(size.width * i / 3f, 0f), Offset(size.width * i / 3f, size.height), sw)
                        drawLine(c, Offset(0f, size.height * i / 3f), Offset(size.width, size.height * i / 3f), sw)
                    }
                }
                if (ring != null) {
                    val r = 38.dp.toPx()
                    drawRoundRect(
                        Yellow,
                        topLeft = ring - Offset(r, r),
                        size = Size(2 * r, 2 * r),
                        cornerRadius = CornerRadius(4.dp.toPx()),
                        style = Stroke(1.6.dp.toPx()),
                    )
                }
                if (ctl.cinematic && video) {
                    val c = Offset(ctl.focusUiX * size.width, (1f - ctl.focusUiY) * size.height)
                    drawCircle(Color.White.copy(alpha = 0.85f), 7.dp.toPx(), c, style = Stroke(1.6.dp.toPx()))
                }
            }

            if (!video) {
                ZoomPills(ctl, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp))
            }
        }

        // ---------------- bilah atas ----------------
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .fillMaxWidth()
                .height(52.dp)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val flashOn = ctl.hasFlash && ctl.flash != FlashMode.OFF
            TopIcon(onClick = { ctl.cycleFlash() }) {
                Icon(
                    when {
                        !ctl.hasFlash || ctl.flash == FlashMode.OFF -> Icons.Filled.FlashOff
                        ctl.flash == FlashMode.AUTO -> Icons.Filled.FlashAuto
                        else -> Icons.Filled.FlashOn
                    },
                    contentDescription = "Flash",
                    tint = if (flashOn) Yellow else Color.White,
                )
            }
            if (ctl.mode == CaptureMode.PHOTO) {
                TopIcon(onClick = { ctl.toggleLive() }) { LiveIcon(on = ctl.live) }
            }
            if (ctl.mode == CaptureMode.AI) {
                Icon(Icons.Filled.AutoAwesome, contentDescription = "AI", tint = Yellow, modifier = Modifier.size(22.dp))
            }
            if (video) {
                GlassChip(
                    "Stabil: ${ctl.stab.label}",
                    selected = ctl.stab != StabMode.OFF,
                    onClick = { ctl.cycleStab() },
                )
                GlassChip("Sinematik", selected = ctl.cinematic, onClick = { ctl.toggleCinematic() })
            }
            Box(Modifier.weight(1f))
            if (ctl.timer > 0) {
                Text("${ctl.timer}d", color = Yellow, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            TopIcon(onClick = { showSettings = true }) {
                Icon(Icons.Filled.Settings, contentDescription = "Pengaturan", tint = Color.White)
            }
        }

        // Timer rekam
        if (ctl.isRecording) {
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(top = 56.dp)
                    .clip(CircleShape)
                    .background(Color(0xCCFF3B30))
                    .padding(horizontal = 12.dp, vertical = 4.dp),
            ) {
                Text(
                    "%02d:%02d".format(ctl.seconds / 60, ctl.seconds % 60),
                    color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }

        // ---------------- kontrol bawah ----------------
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .then(
                    if (video) Modifier.background(
                        Brush.verticalGradient(listOf(Color.Transparent, Color(0xAA000000))),
                    ) else Modifier,
                )
                .navigationBarsPadding()
                .padding(top = 8.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (video) ZoomPills(ctl)

            if (video && ctl.cinematic) {
                Row(
                    Modifier.fillMaxWidth(0.8f),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("ƒ", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    Slider(
                        value = ctl.blur,
                        onValueChange = { ctl.changeBlur(it) },
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = Color.White,
                            activeTrackColor = Color.White,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        ),
                    )
                    Text("blur", color = Color.White.copy(alpha = 0.8f), fontSize = 12.sp)
                }
            }

            // Pemilih mode
            Row(horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.CenterVertically) {
                ModeLabel("VIDEO", ctl.mode == CaptureMode.VIDEO) { ctl.changeMode(CaptureMode.VIDEO) }
                ModeLabel("FOTO", ctl.mode == CaptureMode.PHOTO) { ctl.changeMode(CaptureMode.PHOTO) }
                ModeLabel("AI", ctl.mode == CaptureMode.AI) { ctl.changeMode(CaptureMode.AI) }
            }

            // Galeri - Rana - Balik kamera
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 28.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    Modifier.size(52.dp).liquidPress(onOpenGallery)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White.copy(alpha = 0.12f))
                        .border(1.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(12.dp)),
                ) {
                    if (latest != null) {
                        AsyncImage(
                            model = latest.uri, imageLoader = loader, contentDescription = "Galeri",
                            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Shutter(
                    video = video,
                    recording = ctl.isRecording,
                    onClick = { ctl.onShutter() },
                )
                Box(
                    Modifier.size(52.dp).liquidPress { ctl.flip() }
                        .clip(CircleShape).background(Color.White.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Filled.FlipCameraAndroid, contentDescription = "Balik kamera", tint = Color.White)
                }
            }
        }

        // Hitung mundur timer
        if (ctl.countdown > 0) {
            Text(
                ctl.countdown.toString(),
                modifier = Modifier.align(Alignment.Center),
                color = Yellow, fontSize = 96.sp, fontWeight = FontWeight.Bold,
            )
        }

        // Toast
        if (msg != null) {
            Box(
                Modifier.align(Alignment.Center)
                    .padding(horizontal = 32.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Color(0xCC000000))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) { Text(msg, color = Color.White, fontSize = 14.sp) }
        }

        // ---------------- pengaturan ----------------
        if (showSettings) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0x77000000))
                    .pointerInput(Unit) { detectTapGestures { showSettings = false } },
            )
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(Color(0xF2151517))
                    .pointerInput(Unit) { detectTapGestures { } }
                    .navigationBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Pengaturan kamera", color = Color.White, fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    )
                    Box(Modifier.size(36.dp).clickable { showSettings = false }, contentAlignment = Alignment.Center) {
                        Icon(Icons.Filled.Close, contentDescription = "Tutup", tint = Color.White)
                    }
                }

                SettingRow("Garis bantu (grid)") {
                    Switch(checked = ctl.grid, onCheckedChange = { ctl.toggleGrid() })
                }
                SettingRow("Timer") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassChip("Mati", ctl.timer == 0) { ctl.chooseTimer(0) }
                        GlassChip("3d", ctl.timer == 3) { ctl.chooseTimer(3) }
                        GlassChip("10d", ctl.timer == 10) { ctl.chooseTimer(10) }
                    }
                }
                SettingRow("Kualitas video") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        VideoQ.values().forEach { q ->
                            GlassChip(q.label, ctl.videoQ == q) { ctl.chooseVideoQ(q) }
                        }
                    }
                }
                SettingRow("Stabil (video)") {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        StabMode.values().forEach { s ->
                            GlassChip(s.label, ctl.stab == s) { ctl.changeStab(s) }
                        }
                    }
                }
                if (ctl.evMax > ctl.evMin) {
                    Column {
                        Row {
                            Text("Eksposur", color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
                            Text(
                                "%+.1f EV".format(ctl.evIndex * ctl.evStep),
                                color = Yellow, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            )
                        }
                        Slider(
                            value = ctl.evIndex.toFloat(),
                            onValueChange = { ctl.setEv(it.roundToInt()) },
                            valueRange = ctl.evMin.toFloat()..ctl.evMax.toFloat(),
                            colors = SliderDefaults.colors(
                                thumbColor = Color.White,
                                activeTrackColor = Yellow,
                                inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                            ),
                        )
                    }
                }
            }
        }

        // ---------------- proses AI ----------------
        val busyText = ctl.busy
        if (busyText != null) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color(0xAA000000))
                    .pointerInput(Unit) { detectTapGestures { } },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    CircularProgressIndicator(color = Color.White)
                    Text(busyText, color = Color.White, fontSize = 15.sp)
                }
            }
        }
    }
}

@Composable
private fun TopIcon(onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier.size(40.dp).liquidPress(onClick),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Ikon Live ala iPhone: lingkaran konsentris; dicoret saat mati. */
@Composable
private fun LiveIcon(on: Boolean) {
    val c = if (on) Yellow else Color.White
    Canvas(Modifier.size(26.dp)) {
        val ctr = Offset(size.width / 2f, size.height / 2f)
        drawCircle(c, size.minDimension * 0.46f, ctr, style = Stroke(1.6.dp.toPx()))
        drawCircle(c, size.minDimension * 0.30f, ctr, style = Stroke(1.6.dp.toPx()))
        drawCircle(c, size.minDimension * 0.11f, ctr)
        if (!on) {
            drawLine(
                c, Offset(size.width * 0.12f, size.height * 0.88f),
                Offset(size.width * 0.88f, size.height * 0.12f), 2.dp.toPx(),
            )
        }
    }
}

@Composable
private fun ZoomPills(ctl: CameraController, modifier: Modifier = Modifier) {
    val stops = buildList {
        if (ctl.minZoom < 0.95f) add(ctl.minZoom)
        add(1f)
        if (ctl.maxZoom >= 2f) add(2f)
    }
    Row(
        modifier.clip(CircleShape).background(Color(0x66000000)).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        stops.forEach { z ->
            val sel = abs(ctl.zoom - z) < 0.08f
            val base = if (z < 1f) "%.1f".format(z).replace("0.", ".").replace("0,", ",") else "${z.toInt()}"
            Box(
                Modifier
                    .size(38.dp)
                    .liquidPress { ctl.applyZoom(z) }
                    .clip(CircleShape)
                    .background(if (sel) Color(0xCC000000) else Color.Transparent),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    if (sel) base + "×" else base,
                    color = if (sel) Yellow else Color.White,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }
}

@Composable
private fun ModeLabel(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        modifier = Modifier.clickable(onClick = onClick).padding(horizontal = 4.dp, vertical = 4.dp),
        color = if (selected) Yellow else Color.White.copy(alpha = 0.75f),
        fontSize = 14.sp,
        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
    )
}

@Composable
private fun SettingRow(title: String, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
        content()
    }
}

@Composable
private fun Shutter(video: Boolean, recording: Boolean, onClick: () -> Unit) {
    val inner by animateDpAsState(if (recording) 28.dp else 58.dp, label = "inner")
    val corner by animateDpAsState(if (recording) 8.dp else 29.dp, label = "corner")
    Box(
        Modifier.size(76.dp).liquidPress(onClick)
            .border(4.dp, Color.White, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(inner)
                .clip(RoundedCornerShape(corner))
                .background(if (video) Color(0xFFFF3B30) else Color.White),
        )
    }
}
