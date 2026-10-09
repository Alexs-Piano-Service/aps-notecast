package com.alexanderpeppe.pianobeam.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.alexanderpeppe.pianobeam.R
import com.alexanderpeppe.pianobeam.data.AppSettings
import com.alexanderpeppe.pianobeam.midi.GeneralMidi

@Composable
fun InstrumentLockControl(settings: AppSettings, onSettingsChange: (AppSettings) -> Unit) {
    var showPicker by rememberSaveable { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.instrument_lock_title), fontWeight = FontWeight.SemiBold)
        Text(
            stringResource(R.string.instrument_lock_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { showPicker = true }, modifier = Modifier.weight(1f)) {
                Text(settings.lockedInstrumentProgram?.let(GeneralMidi::programLabel)
                    ?: stringResource(R.string.instrument_lock_choose))
            }
            if (settings.lockedInstrumentProgram != null) {
                TextButton(onClick = { onSettingsChange(settings.copy(lockedInstrumentProgram = null)) }) {
                    Text(stringResource(R.string.instrument_lock_unlock))
                }
            }
        }
    }
    if (showPicker) {
        var query by rememberSaveable { mutableStateOf("") }
        fun select(program: Int?) {
            showPicker = false
            onSettingsChange(settings.copy(
                lockedInstrumentProgram = program,
                mergeAllInstrumentsToPianoChannel = if (program != null) false else settings.mergeAllInstrumentsToPianoChannel
            ))
        }
        AlertDialog(
            onDismissRequest = { showPicker = false },
            title = { Text(stringResource(R.string.instrument_lock_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        label = { Text(stringResource(R.string.instrument_lock_search)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    LazyColumn(Modifier.heightIn(max = 360.dp)) {
                        item {
                            InstrumentLockOption(
                                label = stringResource(R.string.instrument_lock_off),
                                selected = settings.lockedInstrumentProgram == null,
                                onClick = { select(null) }
                            )
                        }
                        items(GeneralMidi.programNames.indices.filter {
                            GeneralMidi.programLabel(it).contains(query.trim(), ignoreCase = true)
                        }, key = { it }) { program ->
                            InstrumentLockOption(
                                label = GeneralMidi.programLabel(program),
                                selected = settings.lockedInstrumentProgram == program,
                                onClick = { select(program) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPicker = false }) { Text(stringResource(R.string.action_cancel)) }
            }
        )
    }
}

@Composable
private fun InstrumentLockOption(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(selected = selected, onClick = onClick)
        Text(label)
    }
}
