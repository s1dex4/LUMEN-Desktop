package com.music.rambox.desktop

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp

/** OAuth token entry and account status for Yandex Music. */
@Composable
internal fun DesktopYandexConnectDialog(
    connected: Boolean,
    accountName: String?,
    busy: Boolean,
    error: String?,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Яндекс Музыка") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (connected) {
                    Text("Аккаунт подключён")
                    Text(accountName.orEmpty().ifBlank { "Яндекс Музыка" })
                    Text("Токен хранится в защищённом хранилище этого компьютера.")
                } else {
                    Text("Вставь OAuth-токен своего аккаунта Яндекс Музыки.")
                    OutlinedTextField(
                        value = token,
                        onValueChange = { token = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("OAuth-токен") },
                        placeholder = { Text("Вставь токен сюда") },
                        visualTransformation = if (tokenVisible) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        supportingText = { Text("Токен проверяется до сохранения и не попадает в GitHub.") },
                    )
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = { tokenVisible = !tokenVisible }) {
                            Text(if (tokenVisible) "Скрыть токен" else "Показать токен")
                        }
                    }
                }
                if (!error.isNullOrBlank()) {
                    Text(error)
                }
            }
        },
        confirmButton = {
            if (connected) {
                TextButton(enabled = !busy, onClick = onDisconnect) { Text("Отключить") }
            } else {
                Button(
                    enabled = !busy && token.trim().length >= 20,
                    onClick = { onConnect(token.trim()) },
                ) {
                    if (busy) {
                        CircularProgressIndicator()
                    } else {
                        Text("Подключить")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = onDismiss) { Text("Закрыть") }
        },
    )
}
