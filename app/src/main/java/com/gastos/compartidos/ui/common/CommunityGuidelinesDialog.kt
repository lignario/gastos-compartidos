package com.gastos.compartidos.ui.common

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp
import com.gastos.compartidos.R

@Composable
fun CommunityGuidelinesDialog(
    readOnly: Boolean = false,
    saving: Boolean = false,
    error: String? = null,
    onAccept: () -> Unit = {},
    onRetry: () -> Unit = {},
    onDecline: () -> Unit = {},
    onClose: () -> Unit = {},
) {
    var checked by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (readOnly) onClose() },
        title = { Text(stringResource(R.string.community_rules_title)) },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 440.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.community_rules_intro))
                Text(stringResource(R.string.community_rules_prohibited))
                Text(stringResource(R.string.community_rules_moderation))
                Text(
                    stringResource(R.string.community_rules_privacy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.outline,
                )
                if (!readOnly) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { checked = it })
                        Text(stringResource(R.string.community_rules_checkbox))
                    }
                }
                if (error != null) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (readOnly) {
                TextButton(onClick = onClose) { Text(stringResource(R.string.close)) }
            } else {
                Button(
                    onClick = onAccept,
                    enabled = checked && !saving,
                ) {
                    if (saving) CircularProgressIndicator()
                    else Text(stringResource(R.string.community_rules_accept))
                }
            }
        },
        dismissButton = {
            if (!readOnly) {
                Column {
                    if (error != null) {
                        TextButton(onClick = onRetry, enabled = !saving) {
                            Text(stringResource(R.string.community_rules_retry))
                        }
                    }
                    TextButton(onClick = onDecline, enabled = !saving) {
                        Text(stringResource(R.string.community_rules_decline))
                    }
                }
            }
        },
    )
}
