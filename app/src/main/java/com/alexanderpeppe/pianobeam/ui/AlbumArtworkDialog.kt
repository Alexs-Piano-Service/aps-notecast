package com.alexanderpeppe.pianobeam.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.alexanderpeppe.pianobeam.R
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun AlbumArtworkDialog(
    artworkFile: File?,
    title: String,
    playing: Boolean,
    canSkip: Boolean,
    canPlayPause: Boolean = true,
    canStop: Boolean = true,
    onDismiss: () -> Unit,
    onPlayPause: () -> Unit,
    onStop: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        HideArtworkSystemBars()
        var controlsVisible by rememberSaveable { mutableStateOf(true) }
        val controlsAction = stringResource(if (controlsVisible) R.string.artwork_hide_controls else R.string.artwork_show_controls)
        BoxWithConstraints(
            Modifier.fillMaxSize().background(Color.Black).clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClickLabel = controlsAction,
                onClick = { controlsVisible = !controlsVisible }
            )
        ) {
            val density = LocalDensity.current
            val width = with(density) { maxWidth.roundToPx() }.coerceAtLeast(1)
            val height = with(density) { maxHeight.roundToPx() }.coerceAtLeast(1)
            key(artworkFile, width, height) {
                ArtworkImage(artworkFile, title, width, height)
            }
            if (controlsVisible) {
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(12.dp)
                        .background(Color.Black.copy(alpha = 0.65f), CircleShape),
                    colors = IconButtonDefaults.iconButtonColors(contentColor = Color.White)
                ) {
                    Icon(Icons.Default.Close, stringResource(R.string.cd_close))
                }
                Column(
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.9f))))
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(start = 24.dp, end = 24.dp, top = 40.dp, bottom = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleLarge,
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        val colors = IconButtonDefaults.iconButtonColors(
                            contentColor = Color.White,
                            disabledContentColor = Color.White.copy(alpha = 0.38f)
                        )
                        IconButton(onClick = onPrevious, enabled = canSkip, colors = colors) {
                            Icon(Icons.Default.SkipPrevious, stringResource(R.string.cd_previous), Modifier.size(32.dp))
                        }
                        IconButton(onClick = onPlayPause, enabled = canPlayPause, modifier = Modifier.size(64.dp), colors = colors) {
                            Icon(
                                if (playing) Icons.Default.Pause else Icons.Default.PlayArrow,
                                stringResource(if (playing) R.string.cd_pause_title else R.string.cd_play_title, title),
                                Modifier.size(44.dp)
                            )
                        }
                        IconButton(onClick = onNext, enabled = canSkip, colors = colors) {
                            Icon(Icons.Default.SkipNext, stringResource(R.string.cd_next), Modifier.size(32.dp))
                        }
                        IconButton(onClick = onStop, enabled = canStop, colors = colors) {
                            Icon(Icons.Default.Stop, stringResource(R.string.action_stop), Modifier.size(32.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtworkImage(file: File?, title: String, width: Int, height: Int) {
    val loaded by produceState(initialValue = ArtworkLoadResult(loading = file != null), file, width, height) {
        value = ArtworkLoadResult(bitmap = file?.let { withContext(Dispatchers.IO) { decodeArtworkBitmap(it, width, height) } })
    }
    val image = remember(loaded.bitmap) { loaded.bitmap?.asImageBitmap() }
    if (image != null) {
        Image(
            bitmap = image,
            contentDescription = stringResource(R.string.artwork_image_description, title),
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Fit
        )
    } else {
        Column(
            modifier = Modifier.fillMaxSize().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (loaded.loading) {
                CircularProgressIndicator(color = Color.White)
            } else {
                Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.White.copy(alpha = 0.65f), modifier = Modifier.size(80.dp))
                Text(
                    stringResource(R.string.artwork_unavailable),
                    color = Color.White.copy(alpha = 0.8f),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(top = 16.dp)
                )
            }
        }
    }
}

private data class ArtworkLoadResult(val loading: Boolean = false, val bitmap: Bitmap? = null)

@Composable
private fun HideArtworkSystemBars() {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = (view.parent as? DialogWindowProvider)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val priorInsets = window?.decorView?.let { ViewCompat.getRootWindowInsets(it) }
        val statusBarsWereVisible = priorInsets?.isVisible(WindowInsetsCompat.Type.statusBars()) ?: true
        val navigationBarsWereVisible = priorInsets?.isVisible(WindowInsetsCompat.Type.navigationBars()) ?: true
        val priorBehavior = controller?.systemBarsBehavior
        controller?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            if (priorBehavior != null) controller.systemBarsBehavior = priorBehavior
            if (statusBarsWereVisible) controller?.show(WindowInsetsCompat.Type.statusBars())
            if (navigationBarsWereVisible) controller?.show(WindowInsetsCompat.Type.navigationBars())
        }
    }
}
