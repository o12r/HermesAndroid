package dev.oscar.hermes

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Seconds the PC waits after a reboot / shutdown command (relay: POST /pc/power/...). */
private const val POWER_DELAY_S = 15

/**
 * Restart buttons (gateway / relay / tray) and whole-PC restart / shut down. Each asks first, then shows busy and the result.
 * A PC reboot or shutdown can be cancelled for [POWER_DELAY_S] s after it was sent. Shutdown asks a second time.
 * [hostId] is the host this card belongs to (the PC page's host): every command goes there, and a failure shows the relay's reason.
 */
@Composable
fun PcRestartCard(vm: ChatViewModel, hostId: String) {
    var pending by remember { mutableStateOf<PcRestart.Target?>(null) }
    var busy by remember { mutableStateOf<PcRestart.Target?>(null) }
    var result by remember { mutableStateOf<PcRestart.Outcome?>(null) }
    var powerAsk by remember { mutableStateOf<PcRestart.PowerTarget?>(null) }
    var powerSure by remember { mutableStateOf(false) }      // shutdown: first dialog confirmed, second one shown
    var powerBusy by remember { mutableStateOf(false) }
    var powerKind by remember { mutableStateOf<PcRestart.PowerTarget?>(null) }   // set while the cancel window runs
    var powerLeft by remember { mutableStateOf(0) }
    var powerHost by remember { mutableStateOf("") }          // host the command went to (cancel goes there too)
    var powerNote by remember { mutableStateOf<Int?>(null) }
    var powerErr by remember { mutableStateOf<String?>(null) }   // the relay's reason for the last failed power command or cancel
    val scope = rememberCoroutineScope()
    LaunchedEffect(powerKind) {
        if (powerKind != null) {
            powerLeft = POWER_DELAY_S
            while (powerLeft > 0) { delay(1000); powerLeft-- }
            powerKind = null
        }
    }
    val locked = busy != null || powerBusy || powerKind != null
    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.rst_title), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary)
                InfoIcon(stringResource(R.string.rst_info_title), stringResource(R.string.rst_info_text))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PcRestart.Target.values().forEach { t ->
                    OutlinedButton(onClick = { pending = t }, enabled = !locked) {
                        Text(stringResource(labelOf(t)), maxLines = 1)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(onClick = { powerAsk = PcRestart.PowerTarget.REBOOT }, enabled = !locked) {
                    Text(stringResource(R.string.rst_pc_restart), maxLines = 1)
                }
                OutlinedButton(onClick = { powerAsk = PcRestart.PowerTarget.SHUTDOWN }, enabled = !locked) {
                    Text(stringResource(R.string.rst_pc_shutdown), maxLines = 1)
                }
            }
            if (busy != null || powerBusy) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(" " + stringResource(R.string.rst_busy), style = MaterialTheme.typography.labelSmall)
                }
            }
            powerKind?.let { k ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (k == PcRestart.PowerTarget.REBOOT) R.string.rst_power_pending_restart else R.string.rst_power_pending_shutdown, powerLeft),
                        style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                    OutlinedButton(onClick = {
                        scope.launch {
                            val r = vm.c.pcs.abortPowerPc(powerHost)
                            if (r.ok) { powerKind = null; powerNote = R.string.rst_power_cancelled; powerErr = null }
                            else { powerNote = R.string.rst_power_fail; powerErr = r.error }
                        }
                    }) { Text(stringResource(R.string.rst_power_cancel)) }
                }
            }
            powerNote?.let { note ->
                Text(if (note == R.string.rst_power_fail) powerErr ?: stringResource(note) else stringResource(note),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (note == R.string.rst_power_cancelled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
            result?.let { r ->
                Text(if (r.ok) stringResource(R.string.rst_ok) else r.error ?: stringResource(R.string.rst_fail),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (r.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        }
    }
    pending?.let { t ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.rst_confirm_title, stringResource(labelOf(t)))) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null; busy = t; result = null
                    scope.launch { result = vm.c.pcs.restartPc(t, hostId); busy = null }
                }) { Text(stringResource(R.string.rst_confirm_yes)) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(R.string.rst_cancel)) } })
    }
    powerAsk?.let { p ->
        if (p == PcRestart.PowerTarget.SHUTDOWN && !powerSure) {
            AlertDialog(onDismissRequest = { powerAsk = null },
                title = { Text(stringResource(R.string.rst_power_shutdown_title)) },
                text = { Text(stringResource(R.string.rst_power_shutdown_text)) },
                confirmButton = { TextButton(onClick = { powerSure = true }) { Text(stringResource(R.string.rst_power_next)) } },
                dismissButton = { TextButton(onClick = { powerAsk = null }) { Text(stringResource(R.string.rst_cancel)) } })
        } else {
            val reboot = p == PcRestart.PowerTarget.REBOOT
            AlertDialog(onDismissRequest = { powerAsk = null; powerSure = false },
                title = { Text(stringResource(if (reboot) R.string.rst_power_restart_title else R.string.rst_power_shutdown2_title)) },
                text = { Text(stringResource(if (reboot) R.string.rst_power_restart_text else R.string.rst_power_shutdown2_text)) },
                confirmButton = {
                    TextButton(onClick = {
                        powerAsk = null; powerSure = false; powerBusy = true; powerNote = null; powerErr = null
                        scope.launch {
                            val r = vm.c.pcs.powerPc(p, hostId)
                            powerBusy = false
                            if (r.ok) { powerHost = hostId; powerKind = p }
                            else { powerNote = R.string.rst_power_fail; powerErr = r.error }
                        }
                    }) { Text(stringResource(if (reboot) R.string.rst_confirm_yes else R.string.rst_power_shutdown_yes)) }
                },
                dismissButton = { TextButton(onClick = { powerAsk = null; powerSure = false }) { Text(stringResource(R.string.rst_cancel)) } })
        }
    }
}

private fun labelOf(t: PcRestart.Target): Int = when (t) {
    PcRestart.Target.GATEWAY -> R.string.rst_gateway
    PcRestart.Target.RELAY -> R.string.rst_relay
    PcRestart.Target.TRAY -> R.string.rst_tray
}
