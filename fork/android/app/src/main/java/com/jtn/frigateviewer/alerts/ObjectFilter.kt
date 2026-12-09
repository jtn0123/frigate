package com.jtn.frigateviewer.alerts

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Clear
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import com.jtn.frigateviewer.R
import com.jtn.frigateviewer.ui.LockAwareAlertDialog

@Composable
internal fun ObjectFilter(camera: String, objects: Set<String>, dismiss: () -> Unit, save: (Set<String>) -> Unit) {
    var text by rememberSaveable(camera) { mutableStateOf(objects.joinToString(", ")) }
    val keyboard = LocalSoftwareKeyboardController.current
    fun done() {
        keyboard?.hide()
        save(text.split(',').map(String::trim).filter(String::isNotEmpty).toSet())
    }
    LockAwareAlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.alert_filter_title, camera)) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { done() }),
                trailingIcon = {
                    if (text.isNotEmpty()) {
                        IconButton(onClick = { text = "" }) {
                            Icon(Icons.Outlined.Clear, contentDescription = stringResource(R.string.alert_clear_labels))
                        }
                    }
                },
                label = { Text(stringResource(R.string.alert_labels)) },
                supportingText = { Text(stringResource(R.string.alert_labels_detail)) },
            )
        },
        confirmButton = {
            TextButton(onClick = ::done) {
                Text(stringResource(R.string.set_done))
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
    )
}
