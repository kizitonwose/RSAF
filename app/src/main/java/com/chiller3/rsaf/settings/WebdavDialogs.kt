/*
 * SPDX-FileCopyrightText: 2026 Kizito Nwose
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.chiller3.rsaf.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.chiller3.rsaf.R
import com.chiller3.rsaf.rclone.RcloneRpc

/** Label shown in brackets after a WebDAV host, eg. "127.0.0.1 (Only this device)". */
@Composable
fun webdavHostLabel(host: String) = when (host) {
    RcloneRpc.WEBDAV_HOST_LOCAL -> stringResource(R.string.webdav_host_local)
    else -> stringResource(R.string.webdav_host_all)
}

@Composable
fun WebdavAddressDialog(
    initialHost: String,
    initialPort: Int,
    onSelect: (String, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var host by rememberSaveable { mutableStateOf(initialHost) }
    val portInput = rememberTextFieldState(initialPort.toString())
    val port = portInput.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }

    AlertDialog(
        title = { Text(text = stringResource(R.string.dialog_webdav_address_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(state = rememberScrollState())) {
                Column(modifier = Modifier.selectableGroup()) {
                    for (h in RcloneRpc.WEBDAV_HOSTS) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .selectable(
                                    selected = host == h,
                                    onClick = { host = h },
                                    role = Role.RadioButton,
                                )
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = host == h, onClick = null)
                            Text(
                                text = "$h (${webdavHostLabel(h)})",
                                modifier = Modifier.padding(start = 16.dp),
                            )
                        }
                    }
                }

                OutlinedTextField(
                    state = portInput,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text(text = stringResource(R.string.dialog_webdav_port_hint)) },
                    isError = port == null,
                    supportingText = {
                        if (port == null) {
                            Text(text = stringResource(R.string.dialog_webdav_port_error))
                        }
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    lineLimits = TextFieldLineLimits.SingleLine,
                )
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = { onSelect(host, port!!) },
                enabled = port != null,
            ) {
                Text(text = stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(text = stringResource(android.R.string.cancel))
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    )
}

/** Both values are optional. Selecting two empty values turns the login off. */
@Composable
fun WebdavLoginDialog(
    initialUser: String,
    initialPass: String,
    onSelect: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val user = rememberTextFieldState(initialUser)
    val pass = rememberTextFieldState(initialPass)

    AlertDialog(
        title = { Text(text = stringResource(R.string.dialog_webdav_login_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(state = rememberScrollState())) {
                Text(text = stringResource(R.string.dialog_webdav_login_message))

                OutlinedTextField(
                    state = user,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text(text = stringResource(R.string.dialog_webdav_login_user_hint)) },
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                    ),
                    lineLimits = TextFieldLineLimits.SingleLine,
                )

                TogglablePasswordField(
                    state = pass,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    label = { Text(text = stringResource(R.string.dialog_webdav_login_pass_hint)) },
                )
            }
        },
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { onSelect(user.text.toString(), pass.text.toString()) }) {
                Text(text = stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onSelect("", "") }) {
                    Text(text = stringResource(R.string.dialog_action_clear))
                }
                TextButton(onClick = onDismiss) {
                    Text(text = stringResource(android.R.string.cancel))
                }
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false,
        ),
    )
}
