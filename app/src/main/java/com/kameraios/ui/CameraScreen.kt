package com.kameraios.ui

import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import coil.ImageLoader
import com.kameraios.camera.CameraController
import com.kameraios.camera.CaptureMode
import com.kameraios.camera.StabMode
import com.kameraios.media.MediaItem
import kotlinx.coroutines.delay

@Composable
fun CameraScreen(
    ctl: CameraController,
    latest: MediaItem?,
    loader: ImageLoader,
    onOpenGallery: () -> Unit,
) {
    val owner = LocalLifecycleOwner.current
    val ctx = LocalContext.current
    val density = LocalDensity.current
    val video = ctl.mode == CaptureMode.VIDEO

    val previewView = remember {
        PreviewView(ctx).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            scaleType = PreviewView.ScaleType.FIT_CENTER
        }
    }
    LaunchedEffect(Unit) { ctl.bind(owner, previewView) }
    DisposableEffect(Unit) { onDispose { ctl.unbind() } }

    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var boxPos by remember { mutableStateOf(Offset.Zero) }
    val panels = remember { mutableStateMapOf<String, Rect>() }

    // Kirim posisi panel kaca ke GPU (uv, sumbu y ke atas)
    LaunchedEffect(Unit) {
        snapshotFlow { Triple(panels.toMap(), boxSize, boxPos) }.collect { (p, s, pos) ->
            if (s.width == 0 || s.height == 0) return@collect
            val w = s.width.toFloat()
            val h = s.height.toFloat()
            val rects = p.values.map { r ->
                floatArrayOf(
                    (r.left - pos.x) / w,
                    1f - (r.bottom - pos.y) / h,
                    (r.right - pos.x) / w,
                    1f - (r.top - pos.y) / h,
                )
            }
            val radUv = with(density) { GlassCorner.toPx() } / h
            ctl.processor.setGlass(rects, radUv)
        }
    }

    // Pesan singkat
    val msg = ctl.message
    LaunchedEffect(msg) {
        if (msg != null) { delay(2500); ctl.message = null }
    }

    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.TopCenter) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(if (video) 9f / 16f else 3f / 4f)
                .onSizeChanged { boxSize = it }
                .onGloballyPositioned { boxPos = it.positionInWindow() }
                .clip(RoundedCornerShape(0.dp)),
        ) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())

            // Ketuk untuk fokus
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(onTap = { o ->
                            ctl.tapFocus(o.x, o.y, size.width.toFloat(), size.height.toFloat())
                        })
                    },
            )

            // Cincin fokus
            val ring = ctl.focusRing
            LaunchedEffect(ring) {
                if (ring != null) { delay(1600); ctl.focusRing = null }
            }
            Canvas(Modifier.fillMaxSize()) {
                if (ring != null) {
                    val r = 38.dp.toPx()
                    drawRoundRect(
                        Color(0xFFFFD60A),
                        topLeft = ring - Offset(r, r),
                        size = Size(2 * r, 2 * r),
                        cornerRadius = CornerRadius(10.dp.toPx()),
                        style = Stroke(2.dp.toPx()),
                    )
                }
                if (ctl.cinematic && video) {
                    val c = Offset(ctl.focusUiX * size.width, (1f - ctl.focusUiY) * size.height)
                    drawCircle(Color.White.copy(alpha = 0.85f), 7.dp.toPx(), c, style = Stroke(1.6.dp.toPx()))
                }
            }

            // ---------------- panel atas ----------------
            GlassPanel(
                key = "top",
                panels = panels,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .fillMaxWidth()
                    .height(56.dp),
            ) {
                Row(
                    Modifier.fillMaxSize().padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (video) {
                        GlassChip(
                            "Stabil: ${ctl.stab.label}",
                            selected = ctl.stab != StabMode.OFF,
                            onClick = { ctl.cycleStab() },
                        )
                        GlassChip(
                            "Sinematik",
                            selected = ctl.cinematic,
                            onClick = { ctl.toggleCinematic() },
                        )
                    }
                    Box(Modifier.weight(1f))
                    Box(
                        Modifier.size(40.dp).liquidPress { ctl.flip() }
                            .clip(CircleShape).background(Color.White.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Filled.FlipCameraAndroid, contentDescription = "Balik kamera", tint = Color.White)
                    }
                }
            }

            // Timer rekam
            if (ctl.isRecording) {
                Box(
                    Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 76.dp)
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

            // Toast
            if (msg != null) {
                Box(
                    Modifier.align(Alignment.Center)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xCC000000))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                ) { Text(msg, color = Color.White, fontSize = 14.sp) }
            }

            // ---------------- panel bawah ----------------
            GlassPanel(
                key = "bottom",
                panels = panels,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .padding(12.dp)
                    .fillMaxWidth(),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(vertical = 14.dp, horizontal = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (video && ctl.cinematic) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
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

                    // Zoom
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val stops = buildList {
                            if (ctl.minZoom < 0.95f) add(ctl.minZoom)
                            add(1f)
                            if (ctl.maxZoom >= 2f) add(2f)
                        }
                        stops.forEach { z ->
                            val label = if (z < 1f) "%.1f×".format(z).replace('.', ',') else "${z.toInt()}×"
                            GlassChip(
                                label,
                                selected = kotlin.math.abs(ctl.zoom - z) < 0.08f,
                                onClick = { ctl.applyZoom(z) },
                            )
                        }
                    }

                    // Mode
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassChip("FOTO", ctl.mode == CaptureMode.PHOTO) { ctl.changeMode(CaptureMode.PHOTO) }
                        GlassChip("VIDEO", ctl.mode == CaptureMode.VIDEO) { ctl.changeMode(CaptureMode.VIDEO) }
                    }

                    // Galeri - Rana - (kosong)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Box(
                            Modifier.size(52.dp).liquidPress(onOpenGallery)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White.copy(alpha = 0.12f))
                                .border(1.dp, Color.White.copy(alpha = 0.6f), RoundedCornerShape(14.dp)),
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
                            onClick = { if (video) ctl.toggleRecord() else ctl.takePhoto() },
                        )
                        Box(Modifier.size(52.dp))
                    }
                }
            }
        }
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
