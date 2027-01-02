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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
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
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.malcerz.acestep.AssistantProjectState
import pl.malcerz.acestep.AssistantWork
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.assistant.AssistantModel
import pl.malcerz.acestep.assistant.AssistantProject
import pl.malcerz.acestep.assistant.AssistantState
import pl.malcerz.acestep.assistant.AssistantStats
import pl.malcerz.acestep.assistant.ChatMessage
import pl.malcerz.acestep.assistant.ChatRole
import pl.malcerz.acestep.assistant.LyricsMode
import pl.malcerz.acestep.assistant.formatAssistantStatsText
import pl.malcerz.acestep.assistant.ownLyricsPreserved
import pl.malcerz.acestep.data.DownloadState
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.Preset
import pl.malcerz.acestep.data.formatBytes

/**
 * Ekran asystenta (etap 2): wybór modelu, czat o pomyśle na utwór i projekt
 * utworu do edycji oraz zatwierdzenia na kartę Twórz. Zakładka Twórz działa
 * ręcznie i niezależnie od tego ekranu. Diagnostyka (backend, statystyki
 * z kopiowaniem) jest zwijana na dole.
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
    val messages by vm.chatMessages.collectAsStateWithLifecycle()
    val work by vm.assistantWork.collectAsStateWithLifecycle()
    val projectState by vm.assistantProject.collectAsStateWithLifecycle()
    val trimNotice by vm.chatTrimNotice.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var input by rememberSaveable { mutableStateOf("") }
    var modeName by rememberSaveable { mutableStateOf(LyricsMode.GENERATED_PL.name) }
    val mode = LyricsMode.entries.firstOrNull { it.name == modeName } ?: LyricsMode.GENERATED_PL
    var ownLyrics by rememberSaveable { mutableStateOf("") }
    var deleting by remember { mutableStateOf<AssistantModel?>(null) }
    // Model czekający na potwierdzenie pobrania mimo innego układu niż SM8845.
    var confirmSoc by remember { mutableStateOf<AssistantModel?>(null) }
    var confirmNewChat by remember { mutableStateOf(false) }
    var diagnostics by rememberSaveable { mutableStateOf(false) }

    val loading = state is AssistantState.Loading
    val generating = state is AssistantState.Generating
    val cancelling = (state as? AssistantState.Generating)?.cancelling == true
    val writing = work == AssistantWork.CHAT
    val preparing = work == AssistantWork.PROJECT
    val busy = loading || generating || work != null
    val downloading = download is DownloadState.Running
    val selectedReady = selected.id in ready
    val loadedSelected = (state as? AssistantState.Ready)?.modelId == selected.id

    // Szczyt RAM bieżącej pracy asystenta (load + generowanie). vm.ramPeak dotyczy
    // tylko generowania muzyki, więc tu liczymy własny, od startu wczytywania
    // albo generowania na już wczytanym modelu.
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
                Text("Czat i projekt utworu", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Porozmawiaj o pomyśle na piosenkę, a potem dotknij „Przygotuj projekt”: " +
                        "asystent ułoży opis stylu, tekst, tempo i tonację do edycji. " +
                        "Po zatwierdzeniu projekt trafi do formularza Twórz — utwór powstanie " +
                        "dopiero po dotknięciu Generuj.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "Wszystko działa lokalnie na telefonie: rozmowa i projekt nie wychodzą " +
                        "z urządzenia, a historia zapisuje się tylko w pamięci aplikacji. " +
                        "Zakładka Twórz działa ręcznie i niezależnie od asystenta.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        (state as? AssistantState.Failed)?.let { failed ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Asystent zgłosił błąd", style = MaterialTheme.typography.titleMedium)
                    Text(failed.message, style = MaterialTheme.typography.bodyMedium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = vm::dismissAssistant) { Text("Zamknij") }
                    }
                }
            }
        }

        // --- Model ---
        Text("Model", style = MaterialTheme.typography.titleLarge)
        Text(
            "Wybór jest ręczny i zapamiętywany: Qwen3-4B to domyślny model, Bielik-4.5B " +
                "to polska alternatywa. Pliki leżą w folderze ${ModelStore.LLM_FOLDER} w pamięci " +
                "telefonu i zostają tam także po odinstalowaniu aplikacji. " +
                "Pobieranie tylko na żądanie, najlepiej przez Wi-Fi.",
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

        when (val s = state) {
            AssistantState.Idle -> Text("Model niewczytany. Wczyta się sam przy pierwszej wiadomości albo projekcie.")
            is AssistantState.Loading -> {
                Text("Wczytywanie: ${labelOf(vm, s.modelId)}…")
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            is AssistantState.Ready -> Text("Gotowy: ${labelOf(vm, s.modelId)}")
            is AssistantState.Generating -> Text(
                if (s.cancelling) "Przerywanie…"
                else if (preparing) "Przygotowywanie projektu: ${labelOf(vm, s.modelId)}…"
                else "Asystent pisze: ${labelOf(vm, s.modelId)}…",
            )
            is AssistantState.Failed -> Text("Model niedostępny po błędzie powyżej.")
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { vm.loadAssistant(selected) },
                enabled = selectedReady && !busy && !loadedSelected && !downloading,
                modifier = Modifier.weight(1f),
            ) { Text(if (loadedSelected) "Załadowany" else "Załaduj") }
            OutlinedButton(
                onClick = vm::releaseAssistant,
                enabled = (state is AssistantState.Ready || loading) && work == null,
                modifier = Modifier.weight(1f),
            ) { Text("Zwolnij") }
        }
        Text(
            "Asystent i silnik muzyczny dzielą NPU i RAM, więc działa tylko jeden naraz: " +
                "załadowanie asystenta zwalnia silnik muzyczny, a generowanie piosenki zwalnia asystenta. " +
                "Historia rozmowy zostaje po zwolnieniu modelu i po restarcie aplikacji.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            "Backend: " + (backendInfo?.devices?.ifBlank { "—" } ?: "— (model niewczytany)"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("RAM telefonu", style = MaterialTheme.typography.titleMedium)
            LinearProgressIndicator(
                { if (ram.totalBytes > 0) ram.usedBytes.toFloat() / ram.totalBytes else 0f },
                Modifier.fillMaxWidth(),
            )
            Text(
                "Zajęte ${formatBytes(ram.usedBytes)} z ${formatBytes(ram.totalBytes)}, " +
                    "razem z systemem i innymi aplikacjami." +
                    (ramPeak?.let { " Szczyt w bieżącej pracy asystenta: ${formatBytes(it)}." } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        HorizontalDivider()

        // --- Czat ---
        Text("Czat", style = MaterialTheme.typography.titleLarge)
        trimNotice?.let { notice ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                ),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(notice, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = vm::dismissTrimNotice) { Text("Zamknij") }
                }
            }
        }
        Card(Modifier.fillMaxWidth().height(420.dp)) {
            val chatScroll = rememberScrollState()
            // Nowa wiadomość i streaming trzymają koniec rozmowy w widoku.
            LaunchedEffect(messages.size, writing) {
                if (chatScroll.maxValue != Int.MAX_VALUE) chatScroll.scrollTo(chatScroll.maxValue)
            }
            LaunchedEffect(answer.length / 160, writing) {
                if (writing && chatScroll.maxValue != Int.MAX_VALUE) {
                    chatScroll.scrollTo(chatScroll.maxValue)
                }
            }
            Column(
                Modifier.fillMaxSize().verticalScroll(chatScroll).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (messages.isEmpty() && !writing) {
                    Text(
                        "Zacznij rozmowę, np.: „Chcę piosenkę o nocnej jeździe rowerem przez Gdańsk, " +
                            "indie pop, refren po polsku”. Asystent pomoże dopracować styl, tekst, " +
                            "tempo i tonację, a projekt utworu przygotujesz przyciskiem poniżej.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                messages.forEach { message -> ChatBubble(message) }
                if (writing) {
                    ChatBubble(
                        ChatMessage(
                            ChatRole.ASSISTANT,
                            answer.ifBlank {
                                if (loading) "Wczytuję model…" else "Asystent pisze…"
                            },
                            0,
                        ),
                        streaming = true,
                    )
                }
            }
        }
        if (!selectedReady) {
            Text(
                "Wybrany model nie jest jeszcze pobrany. Pobierz go w sekcji Model powyżej, " +
                    "inaczej asystent nie odpowie (wiadomość i tak zostanie w historii).",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            OutlinedTextField(
                value = input,
                onValueChange = { input = it },
                label = { Text("Wiadomość") },
                placeholder = { Text("np. Dodaj melancholijny refren o porcie") },
                minLines = 1,
                maxLines = 4,
                enabled = !busy,
                modifier = Modifier.weight(1f),
            )
            Button(
                onClick = { if (vm.sendChat(input)) input = "" },
                enabled = input.isNotBlank() && !busy,
            ) { Text("Wyślij") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = vm::cancelChat,
                enabled = work != null && !cancelling,
                modifier = Modifier.weight(1f),
            ) { Text(if (cancelling) "Przerywanie…" else "Przerwij") }
            OutlinedButton(
                onClick = vm::retryLast,
                enabled = !busy && messages.isNotEmpty(),
                modifier = Modifier.weight(1f),
            ) { Text("Ponów") }
            OutlinedButton(
                onClick = { confirmNewChat = true },
                enabled = !busy && (messages.isNotEmpty() || projectState != null),
                modifier = Modifier.weight(1f),
            ) { Text("Nowa rozmowa") }
        }
        Text(
            "Odpowiedź ma najwyżej 768 tokenów i pojawia się na bieżąco. Kontekst modelu to " +
                "4096 tokenów razem z bazą wiedzy, więc starsze tury są przycinane z komunikatem powyżej.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        HorizontalDivider()

        // --- Projekt utworu ---
        Text("Projekt utworu", style = MaterialTheme.typography.titleLarge)
        Text(
            "Na podstawie rozmowy asystent przygotuje kompletny projekt: tytuł, opis stylu " +
                "po angielsku, tekst z tagami sekcji, język wokalu, tempo, tonację, metrum " +
                "i długość. Podgląd możesz poprawić przed zatwierdzeniem.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column {
            LyricsModeRow(
                label = "Własny tekst",
                note = "Twój tekst przepisany słowo w słowo; asystent dobiera resztę.",
                selected = mode == LyricsMode.OWN,
                enabled = !busy,
            ) { modeName = LyricsMode.OWN.name }
            LyricsModeRow(
                label = "Generowany po polsku",
                note = "Asystent napisze tekst piosenki po polsku.",
                selected = mode == LyricsMode.GENERATED_PL,
                enabled = !busy,
            ) { modeName = LyricsMode.GENERATED_PL.name }
            LyricsModeRow(
                label = "Generowany po angielsku",
                note = "Asystent napisze tekst piosenki po angielsku.",
                selected = mode == LyricsMode.GENERATED_EN,
                enabled = !busy,
            ) { modeName = LyricsMode.GENERATED_EN.name }
            LyricsModeRow(
                label = "Instrumentalny",
                note = "Utwór bez wokalu, sam opis stylu i metadane.",
                selected = mode == LyricsMode.INSTRUMENTAL,
                enabled = !busy,
            ) { modeName = LyricsMode.INSTRUMENTAL.name }
        }
        if (mode == LyricsMode.OWN) {
            OutlinedTextField(
                value = ownLyrics,
                onValueChange = { ownLyrics = it },
                label = { Text("Własny tekst piosenki") },
                placeholder = { Text("[Verse]\n…\n\n[Chorus]\n…") },
                minLines = 6,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                "Asystent ma przepisać ten tekst słowo w słowo (wolno mu dodać tagi sekcji). " +
                    "Po przygotowaniu projektu aplikacja sprawdzi słowa i ostrzeże, jeśli się zmieniły.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Button(
            onClick = { vm.prepareProject(mode, ownLyrics) },
            enabled = !busy && (mode != LyricsMode.OWN || ownLyrics.isNotBlank()),
            modifier = Modifier.fillMaxWidth(),
        ) { Text("Przygotuj projekt") }
        if (preparing) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                if (loading) "Wczytuję model…"
                else "Asystent przygotowuje projekt… odebrano ${answer.length} znaków. " +
                    "Surowy JSON nie jest pokazywany; gotowy projekt pojawi się w podglądzie poniżej.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedButton(
                onClick = vm::cancelChat,
                enabled = !cancelling,
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (cancelling) "Przerywanie…" else "Przerwij przygotowanie") }
        }
        projectState?.let { preview ->
            ProjectPreview(
                preview = preview,
                enabled = !busy,
                onApprove = vm::approveProject,
                onDiscard = vm::discardProject,
            )
        }

        HorizontalDivider()

        // --- Diagnostyka ---
        Row(
            Modifier.fillMaxWidth().clickable { diagnostics = !diagnostics }.padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Diagnostyka", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            Icon(
                if (diagnostics) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                contentDescription = if (diagnostics) "Zwiń diagnostykę" else "Rozwiń diagnostykę",
            )
        }
        if (diagnostics) {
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
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val currentStats = stats
            if (currentStats != null) {
                AssistantStatsCard(currentStats, selected.label)
            } else {
                Text(
                    "Statystyki pojawią się po pierwszym czacie albo projekcie.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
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
    if (confirmNewChat) {
        AlertDialog(
            onDismissRequest = { confirmNewChat = false },
            title = { Text("Nowa rozmowa?") },
            text = {
                Text(
                    "Historia czatu i przygotowany projekt zostaną usunięte z aplikacji. " +
                        "Model asystenta zostaje pobrany i wczytany.",
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmNewChat = false; vm.newChat() }) { Text("Zacznij od nowa") }
            },
            dismissButton = { TextButton(onClick = { confirmNewChat = false }) { Text("Anuluj") } },
        )
    }
}

@Composable
private fun ChatBubble(message: ChatMessage, streaming: Boolean = false) {
    val user = message.role == ChatRole.USER
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (user) Arrangement.End else Arrangement.Start,
    ) {
        Card(
            Modifier.widthIn(max = 320.dp),
            colors = CardDefaults.cardColors(
                containerColor = if (user) {
                    MaterialTheme.colorScheme.primaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                contentColor = if (user) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            ),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    when {
                        user -> "Ty"
                        streaming -> "Asystent pisze…"
                        else -> "Asystent"
                    },
                    style = MaterialTheme.typography.labelSmall,
                )
                SelectionContainer {
                    Text(message.text, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun LyricsModeRow(
    label: String,
    note: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = onSelect, enabled = enabled)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(
                note,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** Edytowalny podgląd projektu; zatwierdzenie wysyła poprawioną wersję do ViewModelu. */
@Composable
private fun ProjectPreview(
    preview: AssistantProjectState,
    enabled: Boolean,
    onApprove: (AssistantProject) -> Unit,
    onDiscard: () -> Unit,
) {
    var edited by remember(preview.revision) { mutableStateOf(preview.project) }
    var bpmText by remember(preview.revision) {
        mutableStateOf(if (preview.project.bpm > 0) preview.project.bpm.toString() else "")
    }
    var durationText by remember(preview.revision) {
        mutableStateOf(preview.project.durationSec.toString())
    }
    val candidate = edited.copy(
        lyrics = if (edited.instrumental) "" else edited.lyrics,
        bpm = bpmText.toIntOrNull() ?: if (bpmText.isBlank()) 0 else -1,
        // "c major" z ręcznej edycji normalizujemy jak Preset; śmieci zostają do walidacji.
        keyscale = Preset.normalizeKey(edited.keyscale).ifEmpty { edited.keyscale.trim() },
        durationSec = durationText.toIntOrNull() ?: -1,
    )
    val errors = candidate.validationErrors()
    val ownChanged = preview.mode == LyricsMode.OWN && !candidate.instrumental &&
        !ownLyricsPreserved(preview.ownLyrics, candidate.lyrics)

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Podgląd projektu", style = MaterialTheme.typography.titleMedium)
            Text(
                "Tryb tekstu: " + when (preview.mode) {
                    LyricsMode.OWN -> "własny tekst"
                    LyricsMode.GENERATED_PL -> "generowany po polsku"
                    LyricsMode.GENERATED_EN -> "generowany po angielsku"
                    LyricsMode.INSTRUMENTAL -> "instrumentalny"
                } + ". Wszystkie pola możesz poprawić; błędy walidacji pokazują się na bieżąco.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (ownChanged) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) {
                    Text(
                        "Uwaga: tekst projektu różni się słowami od Twojego własnego tekstu. " +
                            "Popraw go poniżej, wklej własny tekst z powrotem albo przygotuj projekt jeszcze raz.",
                        Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
            OutlinedTextField(
                value = edited.title,
                onValueChange = { edited = edited.copy(title = it) },
                label = { Text("Tytuł") },
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = edited.caption,
                onValueChange = { edited = edited.copy(caption = it) },
                label = { Text("Caption (opis stylu po angielsku)") },
                minLines = 3,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Instrumentalny", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "Bez wokalu",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = edited.instrumental,
                    onCheckedChange = { edited = edited.copy(instrumental = it) },
                    enabled = enabled,
                )
            }
            if (!edited.instrumental) {
                OutlinedTextField(
                    value = edited.lyrics,
                    onValueChange = { edited = edited.copy(lyrics = it) },
                    label = { Text("Tekst piosenki") },
                    placeholder = { Text("[Verse]\n…\n\n[Chorus]\n…") },
                    minLines = 6,
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = edited.vocalLanguage,
                    onValueChange = { edited = edited.copy(vocalLanguage = it) },
                    label = { Text("Język wokalu (pl, en albo puste = auto)") },
                    enabled = enabled,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = bpmText,
                    onValueChange = { bpmText = it.filter(Char::isDigit).take(3) },
                    label = { Text("Tempo BPM") },
                    placeholder = { Text("puste = auto") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = durationText,
                    onValueChange = { durationText = it.filter(Char::isDigit).take(3) },
                    label = { Text("Długość (s)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = edited.keyscale,
                    onValueChange = { edited = edited.copy(keyscale = it) },
                    label = { Text("Tonacja") },
                    placeholder = { Text("C major albo puste") },
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = edited.timeSignature,
                    onValueChange = { edited = edited.copy(timeSignature = it.filter(Char::isDigit).take(1)) },
                    label = { Text("Metrum") },
                    placeholder = { Text("2, 3, 4, 6 albo puste") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                )
            }
            if (errors.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    errors.forEach { error ->
                        Text(
                            "• $error",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
            Text(
                "Tytuł nie ma pola na karcie Twórz; zostanie zapisany z projektem " +
                    "i pokazany w komunikacie po zatwierdzeniu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { onApprove(candidate) },
                    enabled = enabled && errors.isEmpty(),
                    modifier = Modifier.weight(1f),
                ) { Text("Zatwierdź") }
                OutlinedButton(
                    onClick = onDiscard,
                    enabled = enabled,
                    modifier = Modifier.weight(1f),
                ) { Text("Odrzuć") }
            }
            Text(
                "Zatwierdzenie przenosi pola do formularza Twórz i zwalnia model asystenta, " +
                    "ale nie generuje utworu.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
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
            Text("Statystyki ostatniego generowania", style = MaterialTheme.typography.titleMedium)
            Text(
                "Do porównania modeli zadaj to samo pytanie każdemu z nich w czacie.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StatRow("Urządzenia", stats.devices.ifBlank { "—" })
            StatRow("Wczytywanie modelu (load)", formatMs(stats.loadMs))
            StatRow("Pierwszy token (TTFT)", formatMs(stats.ttftMs))
            StatRow("Prefill", formatTokPerSec(stats.prefillTokPerSec))
            StatRow("Decode", formatTokPerSec(stats.decodeTokPerSec))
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
