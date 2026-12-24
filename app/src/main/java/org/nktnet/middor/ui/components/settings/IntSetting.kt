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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import org.nktnet.middor.R
import kotlin.math.roundToInt

internal class IntSettingRange(min: Int, max: Int) {
    val minimum = min.coerceAtLeast(0)
    val maximum = max.coerceAtLeast(minimum + 1)
    // Material Slider counts only the stops between the two endpoints.
    val integerSteps = maximum - minimum - 1

    fun parse(text: String): Int? = text.toIntOrNull()?.takeIf { it in minimum..maximum }

    fun sliderValue(value: Float): Int = value.roundToInt().coerceIn(minimum, maximum)
}

@Composable
fun IntSetting(
    label: String,
    value: Int,
    min: Int = 0,
    max: Int,
    discrete: Boolean = true,
    info: String,
    enabled: Boolean = true,
    onValueChange: (Int) -> Unit
) {
    var showDialog by remember(enabled) { mutableStateOf(false) }
    val range = remember(min, max) { IntSettingRange(min, max) }
    val safeMin = range.minimum
    val safeMax = range.maximum
    val steps = if (discrete) range.integerSteps else 0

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
        val validValue = range.parse(textValue)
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
                            range.parse(newText)?.let {
                                draftValue = it
                                sliderState.value = draftValue.toFloat()
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = validValue == null,
                    supportingText = if (validValue == null) {
                        {
                            Text(stringResource(R.string.settings_value_range, safeMin, safeMax))
                        }
                    } else null
                )
                Spacer(Modifier.height(16.dp))
                Slider(
                    state = sliderState,
                    onValueChange = {
                        draftValue = range.sliderValue(it)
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
                        enabled = validValue != null,
                        onClick = {
                            range.parse(textValue)?.let {
                                onValueChange(it)
                                showDialog = false
                            }
                        }
                    ) {
                        Text(stringResource(R.string.dialog_confirm))
                    }
                }
            }
        }
    }
}
