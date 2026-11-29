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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Secure Yandex account connection using OAuth Device Flow or a manually supplied token. */
@Composable
internal fun DesktopYandexConnectDialog(
    connected: Boolean,
    accountName: String?,
    busy: Boolean,
    error: String?,
    deviceAuthorization: YandexMusicClient.DeviceAuthorization?,
    onStartDeviceAuth: () -> Unit,
    onOpenVerification: (String) -> Unit,
    onCopyUserCode: (String) -> Unit,
    onConnect: (String) -> Unit,
    onDisconnect: () -> Unit,
    onDismiss: () -> Unit,
) {
    var token by remember { mutableStateOf("") }
    var tokenVisible by remember { mutableStateOf(false) }
    var manualTokenMode by remember { mutableStateOf(false) }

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
                    if (!manualTokenMode) {
                        if (deviceAuthorization == null) {
                            Text("Подключи аккаунт Яндекса без передачи пароля приложению.")
                            Text("LUMEN выдаст одноразовый код. Открой страницу Яндекса, войди в аккаунт и подтверди устройство.")
                        } else {
                            Text("Открой страницу подтверждения Яндекса и введи код:")
                            Text(
                                text = deviceAuthorization.userCode,
                                fontSize = 25.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 3.sp,
                                modifier = Modifier.padding(vertical = 4.dp),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = { onOpenVerification(deviceAuthorization.verificationUrl) },
                                ) { Text("Открыть Яндекс") }
                                TextButton(
                                    onClick = { onCopyUserCode(deviceAuthorization.userCode) },
                                ) { Text("Скопировать код") }
                            }
                            Text("Код действует ${deviceAuthorization.expiresInSeconds} секунд. ${if (busy) "Ожидаем подтверждения…" else "Готов к подтверждению."}")
                        }
                        Button(
                            enabled = !busy,
                            onClick = onStartDeviceAuth,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            if (busy) {
                                CircularProgressIndicator()
                            } else {
                                Text(if (deviceAuthorization == null) "Войти через Яндекс" else "Получить новый код")
                            }
                        }
                        TextButton(
                            enabled = !busy,
                            onClick = { manualTokenMode = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("Ввести OAuth-токен вручную") }
                    } else {
                        Text("Вставь OAuth-токен Яндекс Музыки. Он будет проверен перед сохранением.")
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
                            supportingText = { Text("Токен не попадает в GitHub и хранится в защищённом хранилище.") },
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { tokenVisible = !tokenVisible }) {
                                Text(if (tokenVisible) "Скрыть токен" else "Показать токен")
                            }
                            TextButton(
                                enabled = !busy,
                                onClick = { manualTokenMode = false },
                            ) { Text("Назад") }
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
                TextButton(onClick = onDisconnect) { Text("Отключить") }
            } else if (manualTokenMode) {
                Button(
                    enabled = !busy && token.trim().length >= 20,
                    onClick = { onConnect(token.trim()) },
                ) {
                    if (busy) CircularProgressIndicator() else Text("Подключить")
                }
            }
        },
        dismissButton = {
            TextButton(
                enabled = !busy || deviceAuthorization != null,
                onClick = onDismiss,
            ) {
                Text(if (busy && deviceAuthorization != null) "Отменить вход" else "Закрыть")
            }
        },
    )
}
