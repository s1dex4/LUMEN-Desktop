package com.music.rambox.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun YandexWaveSettingsDialog(
    moodEnergy: String,
    diversity: String,
    language: String,
    saving: Boolean,
    error: String?,
    onApply: (String, String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    var selectedMood by remember(moodEnergy) { mutableStateOf(moodEnergy) }
    var selectedDiversity by remember(diversity) { mutableStateOf(diversity) }
    var selectedLanguage by remember(language) { mutableStateOf(language) }

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("Настройки Моей волны") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    text = "Настрой рекомендации под своё настроение и музыкальные предпочтения.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                WaveOptionPicker(
                    title = "Настроение",
                    selected = selectedMood,
                    options = listOf(
                        "all" to "Любое",
                        "fun" to "Весёлое",
                        "active" to "Активное",
                        "calm" to "Спокойное",
                        "sad" to "Грустное",
                    ),
                    enabled = !saving,
                    onSelected = { selectedMood = it },
                )
                WaveOptionPicker(
                    title = "Разнообразие",
                    selected = selectedDiversity,
                    options = listOf(
                        "default" to "Стандартное",
                        "favorite" to "Больше любимого",
                        "popular" to "Популярное",
                        "discover" to "Больше нового",
                    ),
                    enabled = !saving,
                    onSelected = { selectedDiversity = it },
                )
                WaveOptionPicker(
                    title = "Язык музыки",
                    selected = selectedLanguage,
                    options = listOf(
                        "any" to "Любой",
                        "russian" to "Русский",
                        "not-russian" to "Не русский",
                    ),
                    enabled = !saving,
                    onSelected = { selectedLanguage = it },
                )
                if (error != null) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = { onApply(selectedMood, selectedDiversity, selectedLanguage) },
            ) { Text(if (saving) "Сохраняю…" else "Применить") }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text("Отмена") }
        },
    )
}

@Composable
private fun WaveOptionPicker(
    title: String,
    selected: String,
    options: List<Pair<String, String>>,
    enabled: Boolean,
    onSelected: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    val selectedLabel = options.firstOrNull { it.first == selected }?.second ?: options.first().second
    Column {
        Text(
            text = title,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            androidx.compose.material3.TextButton(
                enabled = enabled,
                onClick = { expanded = true },
            ) { Text(selectedLabel) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                options.forEach { (value, label) ->
                    DropdownMenuItem(
                        text = { Text(label) },
                        onClick = {
                            onSelected(value)
                            expanded = false
                        },
                    )
                }
            }
        }
    }
}