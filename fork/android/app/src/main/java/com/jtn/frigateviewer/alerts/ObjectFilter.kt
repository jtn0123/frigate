package com.jtn.frigateviewer.alerts

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.jtn.frigateviewer.R

@Composable
internal fun ObjectFilter(camera: String, objects: Set<String>, dismiss: () -> Unit, save: (Set<String>) -> Unit) {
    var text by rememberSaveable(camera) { mutableStateOf(objects.joinToString(", ")) }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.alert_filter_title, camera)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                label = { Text(stringResource(R.string.alert_labels)) },
                supportingText = { Text(stringResource(R.string.alert_labels_detail)) },
            )
        },
        confirmButton = {
            TextButton(onClick = { save(text.split(',').map(String::trim).filter(String::isNotEmpty).toSet()) }) {
                Text(stringResource(R.string.set_done))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
