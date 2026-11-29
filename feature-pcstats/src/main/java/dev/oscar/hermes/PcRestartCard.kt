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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/** Restart buttons (gateway / relay / tray) for the PC. Each asks first, then shows busy and the result. */
@Composable
fun PcRestartCard(vm: ChatViewModel) {
    var pending by remember { mutableStateOf<PcRestart.Target?>(null) }
    var busy by remember { mutableStateOf<PcRestart.Target?>(null) }
    var result by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.rst_title), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary)
                InfoIcon(stringResource(R.string.rst_info_title), stringResource(R.string.rst_info_text))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PcRestart.Target.values().forEach { t ->
                    OutlinedButton(onClick = { pending = t }, enabled = busy == null) {
                        Text(stringResource(labelOf(t)), maxLines = 1)
                    }
                }
            }
            if (busy != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(" " + stringResource(R.string.rst_busy), style = MaterialTheme.typography.labelSmall)
                }
            }
            result?.let { ok ->
                Text(stringResource(if (ok) R.string.rst_ok else R.string.rst_fail), style = MaterialTheme.typography.labelSmall,
                    color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
            }
        }
    }
    pending?.let { t ->
        AlertDialog(onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.rst_confirm_title, stringResource(labelOf(t)))) },
            confirmButton = {
                TextButton(onClick = {
                    pending = null; busy = t; result = null
                    scope.launch { result = vm.c.pcs.restartPc(t); busy = null }
                }) { Text(stringResource(R.string.rst_confirm_yes)) }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(R.string.rst_cancel)) } })
    }
}

private fun labelOf(t: PcRestart.Target): Int = when (t) {
    PcRestart.Target.GATEWAY -> R.string.rst_gateway
    PcRestart.Target.RELAY -> R.string.rst_relay
    PcRestart.Target.TRAY -> R.string.rst_tray
}
