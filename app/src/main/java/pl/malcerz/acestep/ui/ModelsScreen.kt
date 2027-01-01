package pl.malcerz.acestep.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.data.Composer
import pl.malcerz.acestep.data.DownloadState
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.Synth
import pl.malcerz.acestep.data.formatBytes
import pl.malcerz.acestep.engine.Backend
import pl.malcerz.acestep.engine.EngineState

@Composable
fun ModelsScreen(vm: MainViewModel) {
    val ready by vm.readyModels.collectAsStateWithLifecycle()
    val download by vm.download.collectAsStateWithLifecycle()
    val legacy by vm.legacyModels.collectAsStateWithLifecycle()
    val access by vm.storageAccess.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var log by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<ModelStore.Spec?>(null) }
    val idle = engine !is EngineState.Running && download !is DownloadState.Running

    LifecycleResumeEffect(Unit) {
        vm.refreshModels()
        onPauseOrDispose {}
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Modele", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Folder w pamięci telefonu: ${ModelStore.FOLDER}. Modele zostają tam także po odinstalowaniu aplikacji.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text("Kompozytor", style = MaterialTheme.typography.titleLarge)
        Column {
            Composer.entries.forEach { c ->
                ChoiceRow(c.label, "${c.note}. ${formatBytes(c.spec.bytes)}", settings.composer == c, idle) {
                    vm.updateSettings { it.copy(composer = c) }
                }
            }
        }
        Text("Synteza dźwięku", style = MaterialTheme.typography.titleLarge)
        Column {
            Synth.entries.forEach { d ->
                ChoiceRow(d.label, "${d.note}. ${formatBytes(d.spec.bytes)}", settings.synth == d, idle) {
                    vm.updateSettings { it.copy(synth = d) }
                }
            }
        }

        Text("Pliki", style = MaterialTheme.typography.titleLarge)
        val required = ModelStore.required(settings.composer, settings.synth)
        Column {
            ModelStore.ALL.filter { it in required || it.fileName in ready }.forEach { spec ->
                val present = spec.fileName in ready
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(spec.label, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            formatBytes(spec.bytes) + if (spec in required) "" else ", nieużywany",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (present) {
                        Icon(Icons.Rounded.CheckCircle, "Pobrany", tint = MaterialTheme.colorScheme.secondary)
                        IconButton(onClick = { deleting = spec }, enabled = idle) {
                            Icon(Icons.Rounded.Delete, "Usuń ${spec.label}")
                        }
                    }
                }
            }
        }

        val missing = required.filterNot { it.fileName in ready }
        when (val d = download) {
            is DownloadState.Running -> {
                Text(
                    when {
                        d.verifying -> "Sprawdzanie: ${d.label}"
                        d.totalBytes > 0 -> "${d.label}: ${formatBytes(d.doneBytes)} z ${formatBytes(d.totalBytes)}"
                        else -> "Łączenie…"
                    },
                )
                if (d.totalBytes > 0 && !d.verifying) {
                    LinearProgressIndicator({ d.doneBytes.toFloat() / d.totalBytes }, Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                OutlinedButton(onClick = vm::stopDownload, modifier = Modifier.fillMaxWidth()) { Text("Wstrzymaj") }
            }
            else -> {
                if (d is DownloadState.Failed) Text(d.message, color = MaterialTheme.colorScheme.error)
                val toDownload = missing.filterNot { it.fileName in legacy }
                if (!access) {
                    Text("Aby czytać i zapisywać modele w tym folderze, aplikacja potrzebuje dostępu do wszystkich plików.")
                    Button(
                        onClick = {
                            val app = Uri.fromParts("package", context.packageName, null)
                            try {
                                context.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, app))
                            } catch (_: ActivityNotFoundException) {
                                context.startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Zezwól na dostęp do plików") }
                } else if (legacy.isNotEmpty()) {
                    val moving = formatBytes(ModelStore.ALL.filter { it.fileName in legacy }.sumOf { it.bytes })
                    Button(onClick = vm::startDownload, modifier = Modifier.fillMaxWidth()) {
                        Text(
                            if (toDownload.isEmpty()) "Przenieś pobrane modele ($moving)"
                            else "Przenieś ($moving) i pobierz (${formatBytes(toDownload.sumOf { it.bytes })})",
                        )
                    }
                } else if (missing.isNotEmpty()) {
                    Button(onClick = vm::startDownload, modifier = Modifier.fillMaxWidth()) {
                        Text("Pobierz (${formatBytes(missing.sumOf { it.bytes })})")
                    }
                    Text(
                        "Najlepiej przez Wi-Fi. Potem aplikacja działa bez internetu.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        HorizontalDivider()
        Text("Na czym liczyć", style = MaterialTheme.typography.titleLarge)
        Text(
            "Ten telefon: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column {
            Backend.entries.forEach { backend ->
                ChoiceRow(backend.label, backend.note, settings.backend == backend, idle) {
                    vm.updateSettings { it.copy(backend = backend) }
                }
            }
        }
        SwitchRow(
            "Trzymaj modele w pamięci",
            "Kolejne piosenki ruszają szybciej, ale zajęte zostaje około " +
                "${formatBytes(required.sumOf { it.bytes } + 500_000_000L)} RAM." +
                if (settings.synth != Synth.TURBO || settings.composer == Composer.LARGE) " Przy dużych modelach Android może przerwać generowanie." else "",
            settings.keepLoaded, enabled = idle,
        ) { on -> vm.updateSettings { it.copy(keepLoaded = on) } }

        HorizontalDivider()
        val ram by vm.ram.collectAsStateWithLifecycle()
        val peak by vm.ramPeak.collectAsStateWithLifecycle()
        Text("RAM telefonu", style = MaterialTheme.typography.titleLarge)
        LinearProgressIndicator({ ram.usedBytes.toFloat() / ram.totalBytes }, Modifier.fillMaxWidth())
        Text("Zajęte ${formatBytes(ram.usedBytes)} z ${formatBytes(ram.totalBytes)}, razem z systemem i innymi aplikacjami.")
        peak?.let {
            Text("Ostatnie generowanie: szczyt ${formatBytes(it.peakBytes)}, przyrost od startu ${formatBytes(it.growthBytes)}.")
        }

        HorizontalDivider()
        OutlinedButton(
            onClick = { scope.launch { log = vm.readLog().ifBlank { "Log jest pusty. Pojawi się po pierwszym generowaniu." } } },
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Pokaż log silnika") }
        OutlinedButton(onClick = { vm.checkUpdate(manual = true) }, modifier = Modifier.fillMaxWidth()) {
            Text("Sprawdź aktualizacje (masz ${vm.version})")
        }
    }

    log?.let { text ->
        AlertDialog(
            onDismissRequest = { log = null },
            title = { Text("Log silnika") },
            text = {
                // Koniec logu jest najważniejszy, więc otwieramy przewinięty do dołu.
                Column(Modifier.verticalScroll(rememberScrollState(Int.MAX_VALUE))) {
                    Text(
                        text, Modifier.horizontalScroll(rememberScrollState()),
                        fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { log = null }) { Text("Zamknij") } },
            dismissButton = {
                TextButton(
                    enabled = vm.logFile().exists(),
                    onClick = {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", vm.logFile())
                        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        context.startActivity(Intent.createChooser(send, "Udostępnij log"))
                    },
                ) { Text("Udostępnij") }
            },
        )
    }
    deleting?.let { spec ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Usunąć model?") },
            text = { Text("${spec.label} zwolni ${formatBytes(spec.bytes)}. Później trzeba go będzie pobrać od nowa.") },
            confirmButton = { TextButton(onClick = { vm.deleteModel(spec); deleting = null }) { Text("Usuń") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Anuluj") } },
        )
    }
}

@Composable
private fun ChoiceRow(title: String, note: String, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect, enabled = enabled)
        Column {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
