package com.kameraios

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.kameraios.camera.CameraController
import com.kameraios.media.MediaItem
import com.kameraios.media.MediaRepo
import com.kameraios.ui.CameraScreen
import com.kameraios.ui.GalleryScreen
import com.kameraios.ui.GlassChip
import com.kameraios.ui.ViewerScreen
import com.kameraios.ui.rememberLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) { App() }
        }
    }
}

private fun hasCamera(ctx: Context) =
    ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

private enum class Screen { CAMERA, GALLERY, VIEWER }

@Composable
private fun App() {
    val ctx = LocalContext.current
    var granted by remember { mutableStateOf(hasCamera(ctx)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        granted = hasCamera(ctx)
    }
    LaunchedEffect(Unit) {
        if (!granted) launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
    }
    if (!granted) {
        Column(
            Modifier.fillMaxSize().background(Color.Black).padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("KameraIOS butuh izin kamera", color = Color.White)
            Box(Modifier.padding(top = 16.dp)) {
                GlassChip("Beri izin") {
                    launcher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
                }
            }
        }
        return
    }

    val ctl = remember { CameraController(ctx.applicationContext) }
    DisposableEffect(Unit) { onDispose { ctl.release() } }
    val loader = rememberLoader()

    var screen by remember { mutableStateOf(Screen.CAMERA) }
    var viewerIndex by remember { mutableIntStateOf(0) }
    var items by remember { mutableStateOf(emptyList<MediaItem>()) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(ctl.mediaVersion, refresh, screen) {
        items = withContext(Dispatchers.IO) { MediaRepo.list(ctx) }
    }

    BackHandler(enabled = screen != Screen.CAMERA) {
        screen = if (screen == Screen.VIEWER) Screen.GALLERY else Screen.CAMERA
    }

    when (screen) {
        Screen.CAMERA -> CameraScreen(
            ctl = ctl,
            latest = items.firstOrNull(),
            loader = loader,
            onOpenGallery = { screen = Screen.GALLERY },
        )

        Screen.GALLERY -> GalleryScreen(
            items = items,
            loader = loader,
            onOpen = { viewerIndex = it; screen = Screen.VIEWER },
            onBack = { screen = Screen.CAMERA },
        )

        Screen.VIEWER -> ViewerScreen(
            items = items,
            start = viewerIndex,
            loader = loader,
            onClose = { screen = Screen.GALLERY },
            onChanged = { refresh++ },
        )
    }
}
