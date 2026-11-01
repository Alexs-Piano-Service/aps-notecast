package com.alexanderpeppe.pianobeam.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.alexanderpeppe.pianobeam.R
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.data.withClearedSongChannelControls

@Composable
fun SongMixControl(
    settings: AppSettings,
    songId: String?,
    songTitle: String?,
    isSongPreview: Boolean,
    onSettingsChange: (AppSettings) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            when {
                songId != null -> stringResource(R.string.song_mix_saved_automatically, songTitle.orEmpty())
                isSongPreview -> stringResource(R.string.song_mix_import_notice)
                else -> stringResource(R.string.song_mix_defaults_notice)
            },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (songId != null && settings.songChannelControls.any { it.songId == songId }) {
            OutlinedButton(
                onClick = { onSettingsChange(settings.withClearedSongChannelControls(songId)) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.song_mix_reset))
            }
            Text(
                stringResource(R.string.song_mix_reset_description),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
