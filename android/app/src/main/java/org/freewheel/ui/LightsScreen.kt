package org.freewheel.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.freewheel.R
import org.freewheel.light.FoundLight
import org.freewheel.light.LightConnection
import org.freewheel.light.LightController
import org.freewheel.light.LightState
import org.freewheel.protocol.LightModes
import org.freewheel.protocol.SmartConfig
import kotlin.math.roundToInt

@Composable
fun LightsScreen(lights: LightController) {
    val ui by lights.state.collectAsState()
    DisposableEffect(Unit) {
        lights.setVisible(true)
        onDispose { lights.setVisible(false) }
    }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        if (ui.lights.isEmpty()) item { Hint(stringResource(R.string.lights_empty)) }
        items(ui.lights, key = { it.address }) { l ->
            LightCard(
                l,
                onConnect = lights::connectAll,
                onMode = { lights.setMode(l.address, it) },
                onConfig = { lights.setSmartConfig(l.address, it) },
                onRemove = { lights.remove(l.address) },
            )
        }
        item {
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                OutlinedButton(onClick = lights::startSearch) { Text(stringResource(R.string.light_add)) }
            }
        }
    }
    ui.found?.let { found ->
        SearchDialog(found, ui.searching, onAdd = lights::add, onSearchAgain = lights::startSearch, onDismiss = lights::cancelSearch)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LightCard(
    l: LightState,
    onConnect: () -> Unit,
    onMode: (Int) -> Unit,
    onConfig: (SmartConfig) -> Unit,
    onRemove: () -> Unit,
) {
    var confirmRemove by remember { mutableStateOf(false) }
    val ready = l.connection == LightConnection.READY
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(l.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        stringResource(if (l.isFront) R.string.light_front else R.string.light_rear) + " · " +
                            stringResource(connectionLabel(l.connection)),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                l.battery?.takeIf { ready }?.let {
                    Text(stringResource(R.string.light_battery, it), style = MaterialTheme.typography.titleMedium)
                }
            }
            if (l.busy || l.connection == LightConnection.SEARCHING || l.connection == LightConnection.CONNECTING) {
                Spacer(Modifier.height(8.dp))
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            l.error?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (ready) {
                Spacer(Modifier.height(12.dp))
                Text(stringResource(R.string.light_mode), style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    l.modes.filter { it.enabled }.forEach { m ->
                        FilterChip(
                            selected = l.mode == m.mode,
                            onClick = { if (l.mode != m.mode) onMode(m.mode) },
                            enabled = !l.busy,
                            label = { Text(modeLabel(m.mode)) },
                        )
                    }
                }
                if (l.configs.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                    Text(stringResource(R.string.light_settings), style = MaterialTheme.typography.labelLarge)
                    l.configs.forEach { c -> ConfigRow(c, enabled = !l.busy, onChange = onConfig) }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (l.connection in listOf(LightConnection.DISCONNECTED, LightConnection.NOT_FOUND, LightConnection.FAILED)) {
                    TextButton(onClick = onConnect) { Text(stringResource(R.string.light_connect)) }
                }
                TextButton(onClick = { confirmRemove = true }) { Text(stringResource(R.string.light_remove)) }
            }
        }
    }
    if (confirmRemove) {
        AlertDialog(
            onDismissRequest = { confirmRemove = false },
            title = { Text(stringResource(R.string.light_remove_title, l.name)) },
            text = { Text(stringResource(R.string.light_remove_text)) },
            confirmButton = { TextButton(onClick = { confirmRemove = false; onRemove() }) { Text(stringResource(R.string.light_remove)) } },
            dismissButton = { TextButton(onClick = { confirmRemove = false }) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** One smart function: a switch, plus a waiting time for those that carry one. */
@Composable
private fun ConfigRow(c: SmartConfig, enabled: Boolean, onChange: (SmartConfig) -> Unit) {
    val (title, text) = configLabels(c.config)
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            val sub = if (c.status == SmartConfig.STATUS_FOLLOW) stringResource(R.string.light_cfg_follow) else text
            if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.width(8.dp))
        Switch(
            checked = c.isOn,
            enabled = enabled,
            onCheckedChange = { on ->
                onChange(c.copy(status = if (on) SmartConfig.STATUS_ON else SmartConfig.STATUS_OFF))
            },
        )
    }
    val seconds = c.userData
    if (seconds != null && c.isOn) {
        // like the vendor app: 30 s steps from 30 s to 20 min
        var steps by remember(seconds) { mutableFloatStateOf((seconds / 30f).coerceIn(1f, 40f)) }
        Text(
            stringResource(R.string.light_wait_time, waitTime((steps.roundToInt() * 30).toLong())),
            style = MaterialTheme.typography.bodySmall,
        )
        Slider(
            value = steps,
            onValueChange = { steps = it },
            valueRange = 1f..40f,
            steps = 38,
            enabled = enabled,
            onValueChangeFinished = {
                val s = steps.roundToInt() * 30L
                if (s != seconds) onChange(c.copy(userData = s))
            },
        )
    }
}

@Composable
private fun SearchDialog(
    found: List<FoundLight>,
    searching: Boolean,
    onAdd: (FoundLight) -> Unit,
    onSearchAgain: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.light_search_title)) },
        text = {
            Column {
                Text(stringResource(R.string.light_search_hint), style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                if (searching) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (!searching && found.isEmpty()) Text(stringResource(R.string.light_search_none))
                found.forEach { f ->
                    val note = when {
                        f.known -> stringResource(R.string.light_known)
                        f.inUpdateMode -> stringResource(R.string.light_update_mode)
                        !f.supported -> stringResource(R.string.light_unsupported)
                        else -> null
                    }
                    Column(
                        Modifier.fillMaxWidth()
                            .clickable(enabled = f.supported && !f.known) { onAdd(f) }
                            .padding(vertical = 10.dp),
                    ) {
                        Text(f.name, style = MaterialTheme.typography.bodyLarge)
                        note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        },
        confirmButton = {
            if (!searching) TextButton(onClick = onSearchAgain) { Text(stringResource(R.string.light_search_again)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

@StringRes
private fun connectionLabel(c: LightConnection) = when (c) {
    LightConnection.DISCONNECTED -> R.string.conn_disconnected
    LightConnection.SEARCHING -> R.string.light_searching
    LightConnection.CONNECTING -> R.string.conn_connecting
    LightConnection.READY -> R.string.conn_connected
    LightConnection.NOT_FOUND -> R.string.light_not_found
    LightConnection.FAILED -> R.string.light_failed
}

@Composable
private fun modeLabel(mode: Int): String = when (mode) {
    LightModes.OFF -> stringResource(R.string.light_mode_off)
    LightModes.HIGH -> stringResource(R.string.light_mode_high)
    LightModes.MID -> stringResource(R.string.light_mode_mid)
    LightModes.LOW -> stringResource(R.string.light_mode_low)
    LightModes.HIGH_BLINK -> stringResource(R.string.light_mode_high_blink)
    LightModes.LOW_BLINK -> stringResource(R.string.light_mode_low_blink)
    LightModes.GRADIENT -> stringResource(R.string.light_mode_pulse)
    LightModes.HBEAM_HIGH -> stringResource(R.string.light_mode_hbeam, stringResource(R.string.light_mode_high))
    LightModes.HBEAM_MID -> stringResource(R.string.light_mode_hbeam, stringResource(R.string.light_mode_mid))
    LightModes.HBEAM_LOW -> stringResource(R.string.light_mode_hbeam, stringResource(R.string.light_mode_low))
    LightModes.LBEAM_HIGH -> stringResource(R.string.light_mode_lbeam, stringResource(R.string.light_mode_high))
    LightModes.LBEAM_MID -> stringResource(R.string.light_mode_lbeam, stringResource(R.string.light_mode_mid))
    LightModes.LBEAM_LOW -> stringResource(R.string.light_mode_lbeam, stringResource(R.string.light_mode_low))
    LightModes.SUPERHIGH -> stringResource(R.string.light_mode_turbo)
    LightModes.SOS -> stringResource(R.string.light_mode_sos)
    LightModes.ROTATION -> stringResource(R.string.light_mode_rotation)
    LightModes.LEFT_TURN -> stringResource(R.string.light_mode_left)
    LightModes.RIGHT_TURN -> stringResource(R.string.light_mode_right)
    LightModes.COMET -> stringResource(R.string.light_mode_comet)
    LightModes.WATERFALL -> stringResource(R.string.light_mode_waterfall)
    LightModes.PINWHEEL -> stringResource(R.string.light_mode_wheel)
    in LightModes.CUSTOM_FIRST until LightModes.CUSTOM_FIRST + 12 ->
        stringResource(R.string.light_mode_custom, mode - LightModes.CUSTOM_FIRST + 1)
    in LightModes.SPECIAL_FIRST until LightModes.SPECIAL_FIRST + 10 ->
        stringResource(R.string.light_mode_special, mode - LightModes.SPECIAL_FIRST + 1)
    else -> stringResource(R.string.light_mode_other, mode)
}

/** Title and explanation of a smart function. */
@Composable
private fun configLabels(config: Int): Pair<String, String> {
    val (title, text) = when (config) {
        SmartConfig.AUTO_LIGHT -> R.string.light_cfg_auto_light to R.string.light_cfg_auto_light_text
        SmartConfig.AUTO_SLEEP -> R.string.light_cfg_auto_sleep to R.string.light_cfg_auto_sleep_text
        SmartConfig.AUTO_LOW -> R.string.light_cfg_auto_low to R.string.light_cfg_auto_low_text
        SmartConfig.AUTO_LOWBAT -> R.string.light_cfg_low_battery to R.string.light_cfg_low_battery_text
        SmartConfig.SYNC_OFF -> R.string.light_cfg_sync_off to R.string.light_cfg_sync_off_text
        SmartConfig.LUMEN_VARY -> R.string.light_cfg_speed to R.string.light_cfg_speed_text
        SmartConfig.TEAM_RIDE -> R.string.light_cfg_team to R.string.light_cfg_team_text
        SmartConfig.BRAKE_LIGHT -> R.string.light_cfg_brake to R.string.light_cfg_brake_text
        SmartConfig.KNOCK_TRANS -> R.string.light_cfg_knock to null
        else -> null to null
    }
    return (title?.let { stringResource(it) } ?: stringResource(R.string.light_cfg_other, config)) to
        (text?.let { stringResource(it) } ?: "")
}

private fun waitTime(seconds: Long): String {
    val m = seconds / 60
    val s = seconds % 60
    return when {
        m == 0L -> "$s s"
        s == 0L -> "$m min"
        else -> "$m min $s s"
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, Modifier.fillMaxWidth().padding(vertical = 16.dp), style = MaterialTheme.typography.bodyMedium)
