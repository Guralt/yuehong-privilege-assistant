package com.GhostKey.app.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.GhostKey.app.device.DeviceBinding
import com.GhostKey.app.viewmodel.ExploitUiState

/** GhostKey controls embedded into the assistant's shared workbench card. */
@Composable
fun AssistantGhostKeyWorkbenchControls(
    state: ExploitUiState,
    wirelessReady: Boolean,
    onRun: (otaUrl: String) -> Unit,
    onParseLocalBoot: (Uri) -> Unit,
    onStop: () -> Unit,
    onConfirmOutOfRange: () -> Unit,
    onDismissOutOfRange: () -> Unit,
    onDismissInjectRisk: () -> Unit,
    onDismissUsbWarning: () -> Unit,
) {
    var otaUrl by rememberSaveable { mutableStateOf("") }
    val bootPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(onParseLocalBoot)
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OutlinedTextField(
            modifier = Modifier.fillMaxWidth(),
            value = otaUrl,
            onValueChange = { otaUrl = it },
            enabled = wirelessReady && !state.isRunning && !state.isParsingBoot,
            label = { Text("OTA link (optional)") },
            placeholder = { Text("Leave empty to fetch automatically via ROM V2") },
            singleLine = true,
            shape = MaterialTheme.shapes.medium,
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Uri,
                imeAction = ImeAction.Done,
            ),
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedButton(
                modifier = Modifier.weight(1f).height(46.dp),
                enabled = wirelessReady && !state.isRunning && !state.isParsingBoot,
                shape = MaterialTheme.shapes.medium,
                onClick = { bootPicker.launch(arrayOf("*/*")) },
            ) {
                Text(if (state.isParsingBoot) "Parsing…" else "Parse local boot")
            }
            if (state.isRunning) {
                OutlinedButton(
                    modifier = Modifier.weight(1f).height(46.dp),
                    shape = MaterialTheme.shapes.medium,
                    onClick = onStop,
                ) {
                    Text("Stop")
                }
            } else {
                Button(
                    modifier = Modifier.weight(1f).height(46.dp),
                    enabled = wirelessReady && !state.isParsingBoot,
                    shape = MaterialTheme.shapes.medium,
                    onClick = { onRun(otaUrl.trim()) },
                ) {
                    Text("Start privilege escalation")
                }
            }
        }
    }

    if (state.showKernelRangeDialog) {
        AlertDialog(
            onDismissRequest = onDismissOutOfRange,
            title = { Text("Kernel outside the verified range") },
            text = { Text("Current kernel ${state.kernelRelease} is outside the verified range ${DeviceBinding.rangeDescription()}. Continue anyway?") },
            confirmButton = { TextButton(onClick = onConfirmOutOfRange) { Text("Continue anyway") } },
            dismissButton = { TextButton(onClick = onDismissOutOfRange) { Text("Cancel") } },
        )
    }
    if (state.showInjectRiskDialog) {
        AlertDialog(
            onDismissRequest = onDismissInjectRisk,
            title = { Text("Injection phase in progress") },
            text = { Text("Do not close the app or interrupt the process. This phase may cause the device to reboot.") },
            confirmButton = { TextButton(onClick = onDismissInjectRisk) { Text("Got it") } },
        )
    }
    if (state.showUsbCloseDialog) {
        AlertDialog(
            onDismissRequest = onDismissUsbWarning,
            title = { Text("USB debugging is still on") },
            text = { Text("Privilege escalation complete. If you no longer need ADB, turn off USB debugging in system settings.") },
            confirmButton = { TextButton(onClick = onDismissUsbWarning) { Text("OK") } },
        )
    }
}
