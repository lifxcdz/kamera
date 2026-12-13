package com.kameraios.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val GlassCorner = 28.dp
val GlassShape = RoundedCornerShape(GlassCorner)

/** Efek "membal" saat ditekan, seperti elemen cair di iOS. */
fun Modifier.liquidPress(onClick: () -> Unit): Modifier = composed {
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val s by animateFloatAsState(
        targetValue = if (pressed) 0.86f else 1f,
        animationSpec = spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium),
        label = "press",
    )
    this
        .graphicsLayer { scaleX = s; scaleY = s }
        .clickable(interactionSource = src, indication = null, onClick = onClick)
}

/**
 * Panel kaca. Jika [key] + [panels] diisi, posisinya dilaporkan ke GPU supaya area preview
 * di belakangnya di-blur & dibiaskan secara live (frosted glass sungguhan).
 * Radius sudut harus [GlassCorner] agar bentuknya sama dengan di shader.
 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    key: String? = null,
    panels: MutableMap<String, Rect>? = null,
    shape: Shape = GlassShape,
    content: @Composable BoxScope.() -> Unit,
) {
    if (key != null && panels != null) {
        DisposableEffect(key) { onDispose { panels.remove(key) } }
    }
    val track = if (key != null && panels != null) {
        Modifier.onGloballyPositioned { panels[key] = it.boundsInWindow() }
    } else Modifier

    Box(
        modifier = modifier
            .then(track)
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = 0.20f), Color.White.copy(alpha = 0.05f)),
                ),
            )
            .drawBehind {
                // kilap (specular) di sisi atas
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = 0.18f),
                        0.45f to Color.Transparent,
                    ),
                )
            }
            .border(
                BorderStroke(
                    1.2.dp,
                    Brush.linearGradient(
                        listOf(
                            Color.White.copy(alpha = 0.90f),
                            Color.White.copy(alpha = 0.06f),
                            Color.White.copy(alpha = 0.35f),
                            Color.White.copy(alpha = 0.75f),
                        ),
                    ),
                ),
                shape,
            ),
        content = content,
    )
}

/** Chip kecil bergaya kaca (tanpa blur backdrop sendiri; duduk di atas panel yang sudah blur). */
@Composable
fun GlassChip(
    text: String,
    selected: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val bg = if (selected) Color.White.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.10f)
    Box(
        modifier = modifier
            .liquidPress(onClick)
            .clip(CircleShape)
            .background(bg)
            .border(
                1.dp,
                Color.White.copy(alpha = if (selected) 0.85f else 0.30f),
                CircleShape,
            )
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            color = Color.White,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        )
    }
}
