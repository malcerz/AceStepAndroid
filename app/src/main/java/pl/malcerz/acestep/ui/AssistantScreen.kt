package pl.malcerz.acestep.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.assistant.AssistantModel
import pl.malcerz.acestep.assistant.AssistantState
import pl.malcerz.acestep.assistant.AssistantStats
import pl.malcerz.acestep.assistant.formatAssistantStatsText
import pl.malcerz.acestep.data.DownloadState
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.formatBytes

private const val EXAMPLE_QUESTION =
    "Wymyśl pomysł na piosenkę o nocnej jeździe rowerem przez Gdańsk: " +
        "styl po angielsku, tempo, tonacja i krótki refren po polsku."

/** Bramka etapu 1: poniżej tylu tokenów na sekundę czat na telefonie nie ma sensu. */
private const val DECODE_GATE_TOK_PER_SEC = 8.0

/**
 * Ekran diagnostyczny spike'a asystenta (etap 1): wybór i pobranie modelu, load,
 * jedno pytanie testowe ze streamingiem i statystyki do porównania modeli.
 * Pełny czat i projekt utworu to kolejny etap; zakładka Twórz działa ręcznie
 * niezależnie od tego ekranu.
 */
@Composable
fun AssistantScreen(vm: MainViewModel) {
    val state by vm.assistant.collectAsStateWithLifecycle()
    val answer by vm.assistantAnswer.collectAsStateWithLifecycle()
    val stats by vm.assistantStats.collectAsStateWithLifecycle()
    val backendInfo by vm.assistantBackendInfo.collectAsStateWithLifecycle()
    val selected by vm.selectedAssistantModel.collectAsStateWithLifecycle()
    val ready by vm.readyAssistantModels.collectAsStateWithLifecycle()
    val present by vm.presentAssistantModels.collectAsStateWithLifecycle()
    val download by vm.download.collectAsStateWithLifecycle()
    val access by vm.storageAccess.collectAsStateWithLifecycle()
    val ram by vm.ram.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var question by rememberSaveable { mutableStateOf(EXAMPLE_QUESTION) }
    var deleting by remember { mutableStateOf<AssistantModel?>(null) }
    // Model czekający na potwierdzenie pobrania mimo innego układu niż SM8845.
    var confirmSoc by remember { mutableStateOf<AssistantModel?>(null) }

    val loading = state is AssistantState.Loading
    val generating = state is AssistantState.Generating
    val busy = loading || generating
    val downloading = download is DownloadState.Running
    val selectedReady = selected.id in ready
    val loadedSelected = (state as? AssistantState.Ready)?.modelId == selected.id

    // Szczyt RAM bieżącego testu (load + generowanie). vm.ramPeak dotyczy tylko
    // generowania muzyki, więc tu liczymy własny, od startu wczytywania albo
    // generowania na już wczytanym modelu.
    var ramPeak by remember { mutableStateOf<Long?>(null) }
    var previousState by remember { mutableStateOf<AssistantState?>(null) }
    LaunchedEffect(state) {
        if (state is AssistantState.Loading ||
            (state is AssistantState.Generating && previousState !is AssistantState.Loading)
        ) {
            ramPeak = null
        }
        previousState = state
    }
    LaunchedEffect(ram.usedBytes, busy) {
        if (busy) ramPeak = maxOf(ramPeak ?: 0L, ram.usedBytes)
    }

    LifecycleResumeEffect(Unit) {
        vm.refreshModels()
        onPauseOrDispose {}
    }

    // Pobranie kilku GB na telefon bez Hexagona v81 ma być świadomą decyzją, nie pomyłką.
    val requestDownload = { model: AssistantModel ->
        if (vm.npuSupported) vm.startAssistantDownload(model) else confirmSoc = model
    }

    Column(
        Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("Asystent", style = MaterialTheme.typography.headlineMedium)
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Harness diagnostyczny (etap 1)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "To jeszcze nie jest czat. Ten ekran sprawdza na telefonie, czy model językowy " +
                        "ruszy na NPU, jak szybko pisze i ile zajmuje RAM-u. Pełny czat i projekt " +
                        "utworu powstaną w kolejnym etapie.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Zakładka Twórz działa ręcznie i niezależnie od asystenta: opis i tekst " +
                        "możesz wpisać sam, bez pobierania modelu asystenta.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Text("Model", style = MaterialTheme.typography.titleLarge)
        Text(
            "Pliki leżą w folderze ${ModelStore.LLM_FOLDER} w pamięci telefonu i zostają tam " +
                "także po odinstalowaniu aplikacji. Pobieranie tylko na żądanie, najlepiej przez Wi-Fi.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column {
            vm.assistantModels.forEach { model ->
                AssistantModelRow(
                    model = model,
                    selected = model.id == selected.id,
                    isReady = model.id in ready,
                    unverified = model.id in present,
                    enabled = !busy,
                    deleteEnabled = !busy && !downloading,
                    onSelect = { vm.selectAssistantModel(model) },
                    onDelete = { deleting = model },
                )
            }
        }

        if (!vm.npuSupported) {
            Text(
                "Ten telefon ma układ ${vm.socModel.ifBlank { "nieznany" }}, a nie Snapdragon 8 Gen 5 " +
                    "(SM8845). Backend NPU (Hexagon v81) nie będzie tu działał; asystent pójdzie na GPU " +
                    "albo CPU, znacznie wolniej, i może się nie uruchomić.",
                color = MaterialTheme.colorScheme.primary,
            )
        }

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
                } else if (!selectedReady) {
                    val unverified = selected.id in present
                    if (unverified) {
                        Text(
                            "Wybrany model jest już na telefonie, ale trzeba sprawdzić jego sumę SHA-256, " +
                                "zanim asystent go użyje. Weryfikacja czyta plik na miejscu, bez pobierania; " +
                                "plik o złej sumie zostanie pobrany od nowa.",
                        )
                    }
                    Button(
                        onClick = { requestDownload(selected) },
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (unverified) "Zweryfikuj model (bez pobierania)"
                            else "Pobierz ${selected.label} (${formatGb(selected.spec.bytes)})",
                        )
                    }
                }
            }
        }

        HorizontalDivider()
        Text("Stan asystenta", style = MaterialTheme.typography.titleLarge)
        when (val s = state) {
            AssistantState.Idle -> Text("Model niewczytany.")
            is AssistantState.Loading -> {
                Text("Wczytywanie: ${labelOf(vm, s.modelId)}…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is AssistantState.Ready -> Text("Gotowy: ${labelOf(vm, s.modelId)}")
            is AssistantState.Generating -> Text(
                if (s.cancelling) "Przerywanie…" else "Generowanie: ${labelOf(vm, s.modelId)}…",
            )
            is AssistantState.Failed -> Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Asystent zgłosił błąd", style = MaterialTheme.typography.titleMedium)
                    Text(s.message, style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = vm::dismissAssistant) { Text("Zamknij") }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.loadAssistant(selected) },
                enabled = selectedReady && !busy && !loadedSelected && !downloading,
                modifier = Modifier.weight(1f),
            ) { Text(if (loadedSelected) "Załadowany" else "Załaduj") }
            OutlinedButton(
                onClick = vm::releaseAssistant,
                enabled = state is AssistantState.Ready || loading,
                modifier = Modifier.weight(1f),
            ) { Text("Zwolnij") }
        }
        Text(
            "Asystent i silnik muzyczny dzielą NPU i RAM, więc działa tylko jeden naraz: " +
                "załadowanie asystenta zwalnia silnik muzyczny, a generowanie piosenki zwalnia asystenta.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (!selectedReady && access && !downloading) {
            Text(
                "Najpierw pobierz wybrany model, potem go załaduj albo od razu zadaj pytanie.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        val info = backendInfo
        if (info != null) {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Backend faktycznie użyty", style = MaterialTheme.typography.titleMedium)
                    StatRow("Urządzenia", info.devices.ifBlank { "—" })
                    if (info.model.isNotBlank()) StatRow("Model", info.model)
                    if (info.layers > 0) StatRow("Warstwy", info.layers.toString())
                    if (info.ctx > 0) StatRow("Kontekst", "${info.ctx} tokenów")
                    if (info.loadMs > 0) StatRow("Wczytywanie", formatMs(info.loadMs))
                    if (info.availableDevices.isNotBlank()) {
                        StatRow("Dostępne urządzenia", info.availableDevices)
                    }
                }
            }
        } else {
            Text(
                "Backend: — (model niewczytany)",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("RAM telefonu", style = MaterialTheme.typography.titleMedium)
            LinearProgressIndicator(
                { if (ram.totalBytes > 0) ram.usedBytes.toFloat() / ram.totalBytes else 0f },
                Modifier.fillMaxWidth(),
            )
            Text(
                "Zajęte ${formatBytes(ram.usedBytes)} z ${formatBytes(ram.totalBytes)}, " +
                    "razem z systemem i innymi aplikacjami." +
                    (ramPeak?.let { " Szczyt w tym teście asystenta: ${formatBytes(it)}." } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        HorizontalDivider()
        Text("Pytanie testowe", style = MaterialTheme.typography.titleLarge)
        OutlinedTextField(
            value = question,
            onValueChange = { question = it },
            label = { Text("Pytanie do asystenta") },
            placeholder = { Text(EXAMPLE_QUESTION) },
            minLines = 3,
            enabled = !generating,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.askAssistant(question) },
                enabled = selectedReady && question.isNotBlank() && !busy &&
                    state !is AssistantState.Failed && !downloading,
                modifier = Modifier.weight(1f),
            ) { Text("Generuj") }
            if (generating) {
                OutlinedButton(
                    onClick = vm::cancelAssistant,
                    enabled = !(state as AssistantState.Generating).cancelling,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if ((state as AssistantState.Generating).cancelling) "Przerywanie…" else "Przerwij")
                }
            }
        }
        Text(
            "Generuj w razie potrzeby najpierw wczyta wybrany model. Odpowiedź ma najwyżej " +
                "512 tokenów i pojawia się na bieżąco poniżej.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        Text("Odpowiedź", style = MaterialTheme.typography.titleLarge)
        Card(Modifier.fillMaxWidth()) {
            val answerScroll = rememberScrollState()
            // Przy streamingu trzymamy koniec odpowiedzi w widoku.
            LaunchedEffect(answer) {
                if (generating && answerScroll.maxValue != Int.MAX_VALUE) {
                    answerScroll.scrollTo(answerScroll.maxValue)
                }
            }
            SelectionContainer {
                Text(
                    answer.ifBlank {
                        if (generating) "…" else "Odpowiedź pojawi się tutaj po dotknięciu Generuj."
                    },
                    Modifier.fillMaxWidth().heightIn(max = 320.dp).verticalScroll(answerScroll).padding(16.dp),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (answer.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.onSurface,
                )
            }
        }

        stats?.let { AssistantStatsCard(it, selected.label) }
    }

    confirmSoc?.let { model ->
        AlertDialog(
            onDismissRequest = { confirmSoc = null },
            title = { Text("Inny układ niż docelowy") },
            text = {
                Text(
                    "Ten telefon ma układ ${vm.socModel.ifBlank { "nieznany" }}, a nie Snapdragon 8 Gen 5 (SM8845). " +
                        "Backend NPU (Hexagon v81) nie będzie tu działał; asystent pójdzie na GPU albo CPU, " +
                        "znacznie wolniej, i może się nie uruchomić. Model ${model.label} zajmuje " +
                        "${formatGb(model.spec.bytes)}. Kontynuować?",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmSoc = null; vm.startAssistantDownload(model) }) {
                    Text("Pobierz mimo to")
                }
            },
            dismissButton = { TextButton(onClick = { confirmSoc = null }) { Text("Anuluj") } },
        )
    }
    deleting?.let { model ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Usunąć model?") },
            text = {
                Text(
                    "${model.label} zwolni ${formatGb(model.spec.bytes)}. " +
                        "Później trzeba go będzie pobrać od nowa.",
                )
            },
            confirmButton = { TextButton(onClick = { vm.deleteAssistantModel(model); deleting = null }) { Text("Usuń") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Anuluj") } },
        )
    }
}

@Composable
private fun AssistantModelRow(
    model: AssistantModel,
    selected: Boolean,
    isReady: Boolean,
    unverified: Boolean,
    enabled: Boolean,
    deleteEnabled: Boolean,
    onSelect: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect, enabled = enabled)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(model.label, style = MaterialTheme.typography.bodyLarge)
            Text(
                "${model.note}. ${formatGb(model.spec.bytes)}, licencja ${model.license}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                when {
                    isReady -> "Pobrany i zweryfikowany"
                    unverified -> "Na telefonie, wymaga weryfikacji"
                    else -> "Niepobrany"
                },
                style = MaterialTheme.typography.bodySmall,
                color = when {
                    isReady -> MaterialTheme.colorScheme.secondary
                    unverified -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
        }
        if (isReady) {
            Icon(Icons.Rounded.CheckCircle, "Pobrany i zweryfikowany", tint = MaterialTheme.colorScheme.secondary)
        }
        if (isReady || unverified) {
            IconButton(onClick = onDelete, enabled = deleteEnabled) {
                Icon(Icons.Rounded.Delete, "Usuń ${model.label}")
            }
        }
    }
}

@Composable
private fun AssistantStatsCard(stats: AssistantStats, modelLabel: String) {
    val context = LocalContext.current
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Statystyki ostatniego testu", style = MaterialTheme.typography.titleMedium)
            Text(
                "Do porównania modeli zadaj to samo pytanie każdemu z nich. Bramka etapu 1: " +
                    "decode co najmniej około 8 tok/s.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StatRow("Urządzenia", stats.devices.ifBlank { "—" })
            StatRow("Wczytywanie modelu (load)", formatMs(stats.loadMs))
            StatRow("Pierwszy token (TTFT)", formatMs(stats.ttftMs))
            StatRow("Prefill", formatTokPerSec(stats.prefillTokPerSec))
            StatRow(
                "Decode",
                formatTokPerSec(stats.decodeTokPerSec) + when {
                    stats.decodeTokPerSec <= 0 -> ""
                    stats.decodeTokPerSec >= DECODE_GATE_TOK_PER_SEC -> " (powyżej bramki 8 tok/s)"
                    else -> " (poniżej bramki 8 tok/s)"
                },
            )
            StatRow("Tokeny promptu", stats.promptTokens.toString())
            StatRow("Wygenerowane tokeny", stats.generatedTokens.toString())
            StatRow("Czas całkowity", formatMs(stats.totalMs))
            StatRow("Fallback na CPU (cpuFallbackMentions)", stats.cpuFallbackMentions.toString())
            StatRow("Wzmianki o CPU w logu (cpuLogMentions)", stats.cpuLogMentions.toString())
            if (stats.cancelled) StatRow("Przerwano", "tak")
            if (stats.cpuFallbackMentions > 0) {
                Text(
                    "Część operacji poszła na CPU zamiast NPU; prędkość i tak liczona wyżej, " +
                        "ale backend nie jest czysto NPU.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(
                        ClipData.newPlainText("Statystyki asystenta", formatAssistantStatsText(stats, modelLabel)),
                    )
                }) { Text("Kopiuj statystyki") }
                OutlinedButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, formatAssistantStatsText(stats, modelLabel))
                    context.startActivity(Intent.createChooser(send, "Udostępnij statystyki"))
                }) { Text("Udostępnij") }
            }
            Text(
                "Pełny log (silnik i asystent) udostępnisz w zakładce Modele: Log silnika → Udostępnij.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun StatRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Text(
            label, Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}

private fun labelOf(vm: MainViewModel, modelId: String): String =
    vm.assistantModels.firstOrNull { it.id == modelId }?.label ?: modelId

/** Rozmiar modelu z dwoma miejscami po przecinku, do porównania 4,28 GB z 5,06 GB. */
private fun formatGb(bytes: Long): String = "%.2f GB".format(bytes / 1e9)

private fun formatMs(ms: Double): String = when {
    ms <= 0 -> "—"
    ms < 1000 -> "%.0f ms".format(ms)
    else -> "%.2f s".format(ms / 1000)
}

private fun formatTokPerSec(value: Double): String =
    if (value <= 0) "—" else "%.1f tok/s".format(value)
