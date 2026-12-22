package org.nktnet.middor.ui.components.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.nktnet.middor.R

@Composable
fun IntSetting(
    label: String,
    value: Int,
    min: Int = 0,
    max: Int,
    steps: Int = 1,
    info: String,
    enabled: Boolean = true,
    onValueChange: (Int) -> Unit
) {
    var showDialog by remember(enabled) { mutableStateOf(false) }
    val safeMin = min.coerceAtLeast(0)
    val safeMax = max.coerceAtLeast(safeMin + 1)

    var draftValue by remember { mutableIntStateOf(value.coerceIn(safeMin, safeMax)) }
    var textValue by remember { mutableStateOf(draftValue.toString()) }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            SettingLabel(label, modifier = Modifier.weight(1f), info = info)
            TextButton(
                enabled = enabled,
                onClick = {
                    draftValue = value.coerceIn(safeMin, safeMax)
                    textValue = draftValue.toString()
                    showDialog = true
                },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text(
                    stringResource(
                        R.string.settings_start_delay_seconds_value,
                        value
                    ),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
        }
    }

    if (showDialog && enabled) {
        val sliderState = remember(safeMin, safeMax, steps) {
            SliderState(
                steps = steps,
                trackRange = safeMin.toFloat()..safeMax.toFloat()
            ).apply {
                this.value = draftValue.toFloat()
            }
        }
        Dialog(onDismissRequest = { showDialog = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(16.dp)
                    )
                    .padding(16.dp)
            ) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                TextField(
                    value = textValue,
                    onValueChange = { newText ->
                        if (newText.isEmpty() || newText.matches(Regex("\\d+"))) {
                            textValue = newText
                            newText.toIntOrNull()?.let {
                                draftValue = it.coerceIn(safeMin, safeMax)
                                sliderState.value = draftValue.toFloat()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(16.dp))
                Slider(
                    state = sliderState,
                    onValueChange = {
                        draftValue = it.toInt().coerceIn(safeMin, safeMax)
                        sliderState.value = draftValue.toFloat()
                        textValue = draftValue.toString()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                )

                Row(
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                ) {
                    TextButton(
                        onClick = { showDialog = false }
                    ) {
                        Text(stringResource(R.string.dialog_cancel))
                    }
                    TextButton(
                        onClick = {
                            onValueChange(draftValue)
                            showDialog = false
                        }
                    ) {
                        Text(stringResource(R.string.dialog_confirm))
                    }
                }
            }
        }
    }
}
