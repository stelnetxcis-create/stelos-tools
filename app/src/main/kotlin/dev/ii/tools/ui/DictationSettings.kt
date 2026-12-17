package dev.ii.tools.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.TextField
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import dev.ii.tools.screen.WhisperNative
import java.text.Normalizer
import java.util.Locale
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ii.tools.R
import dev.ii.tools.screen.DictationModel

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun DictationSettings() {
    val model = DictationModel.get(LocalContext.current)
    val settings by model.settings.collectAsStateWithLifecycle()
    val progress = settings.progress
    var confirm by remember { mutableStateOf(false) }
    CardGroup {
        LanguageRow(settings.language, settings.whisper, model::language)
        if (settings.installed) {
            ToolBlock {
                Choice(
                    stringResource(R.string.dictation_engine),
                    listOf(false to stringResource(R.string.dictation_android), true to stringResource(R.string.dictation_whisper)),
                    settings.whisper, model::select,
                )
            }
        }
        if (settings.installed) {
            ToolRow(
                title = stringResource(R.string.dictation_remove),
                summary = stringResource(if (settings.failed) R.string.dictation_remove_failed else R.string.dictation_installed),
                icon = R.drawable.rounded_delete,
                onClick = { confirm = true },
            )
        } else {
            ToolBlock {
                Hint(stringResource(if (settings.failed) R.string.dictation_failed else R.string.dictation_info))
                if (progress != null) {
                    LinearWavyProgressIndicator(progress = { progress / 100f }, modifier = Modifier.fillMaxWidth())
                    TonalPill(
                        stringResource(R.string.dictation_cancel, progress),
                        onClick = { model.cancel() }, modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    FilledPill(
                        stringResource(R.string.dictation_download), model::download,
                        icon = R.drawable.rounded_download, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.dictation_remove)) },
            text = { Text(stringResource(R.string.dictation_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirm = false; model.remove() }) { Text(stringResource(R.string.dictation_remove)) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

private fun String.searchKey() = Normalizer.normalize(lowercase(), Normalizer.Form.NFD)
    .replace(Regex("\\p{Mn}+"), "")

@Composable
private fun LanguageRow(selected: String, whisper: Boolean, onSelect: (String) -> Unit) {
    val display = LocalConfiguration.current.locales[0]
    val automatic = stringResource(R.string.dictation_auto)
    val system = stringResource(R.string.dictation_system)
    val label = stringResource(R.string.dictation_language)
    fun name(tag: String) = when (tag) {
        "" -> system
        "auto" -> automatic
        else -> Locale.forLanguageTag(tag).getDisplayName(display).replaceFirstChar { it.titlecase(display) }
    }
    var open by remember { mutableStateOf(false) }
    ToolRow(
        title = label,
        summary = if (selected == "auto" && !whisper) stringResource(R.string.dictation_android_auto) else name(selected),
        icon = R.drawable.rounded_mic,
        onClick = { open = true },
    )
    if (!open) return
    var query by remember { mutableStateOf("") }
    val choices = remember(display, whisper, selected) {
        val tags = WhisperNative.languages().split(',').map { if (it == "jw") "jv" else it }
        val all = if (whisper) tags else tags + Locale.getAvailableLocales().filter {
            it.country.isNotEmpty() && it.variant.isEmpty() && it.extensionKeys.isEmpty()
        }.map { it.toLanguageTag() }
        val languages = (all + selected).distinct().filter { it != "auto" && it.isNotBlank() }.sortedBy { name(it) }
        (listOf("auto", "") + languages).map { tag ->
            val locale = Locale.forLanguageTag(tag)
            Triple(tag, name(tag), "${name(tag)} ${locale.getDisplayName(locale)} ${locale.getDisplayName(Locale.ENGLISH)} $tag".searchKey())
        }
    }
    val matches = remember(choices, query) {
        val key = query.trim().searchKey()
        choices.filter { key in it.third }
    }
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(label) },
        text = {
            Column {
                TextField(
                    value = query, onValueChange = { query = it }, singleLine = true,
                    placeholder = { Text(stringResource(R.string.dictation_search)) },
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(matches, key = { it.first }) { (tag, title, _) ->
                        ToolRow(
                            title = title,
                            icon = if (tag == selected) R.drawable.rounded_check else null,
                            tint = if (tag == selected) Tint.PRIMARY else Tint.SECONDARY,
                            onClick = { onSelect(tag); open = false },
                        )
                    }
                    if (matches.isEmpty()) item { Hint(stringResource(R.string.dictation_empty)) }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { open = false }) { Text(stringResource(R.string.cancel)) }
        },
    )
}
