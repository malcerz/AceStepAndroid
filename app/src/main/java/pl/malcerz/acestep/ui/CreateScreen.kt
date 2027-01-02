package pl.malcerz.acestep.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.formatBytes
import pl.malcerz.acestep.engine.EngineService
import pl.malcerz.acestep.engine.EngineState
import pl.malcerz.acestep.engine.Expand
import pl.malcerz.acestep.engine.StageProgress
import kotlin.math.roundToInt

private val languages = listOf(
    "pl" to "Polski", "en" to "Angielski", "es" to "Hiszpański", "de" to "Niemiecki", "fr" to "Francuski",
    "it" to "Włoski", "pt" to "Portugalski", "uk" to "Ukraiński", "ja" to "Japoński", "ko" to "Koreański",
    "" to "Niech model wybierze",
)

private val meters = listOf("" to "Dowolne", "2" to "2/4", "3" to "3/4", "4" to "4/4", "6" to "6/8")

private val keys = listOf("" to "Dowolna") +
    listOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
        .flatMap { listOf("$it major" to "$it-dur", "$it minor" to "$it-moll") }

@Composable
fun CreateScreen(vm: MainViewModel, openModels: () -> Unit) {
    val form by vm.form.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val ready by vm.readyModels.collectAsStateWithLifecycle()
    val present by vm.presentModels.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val required = ModelStore.required(settings.composer, settings.synth)
    val modelsReady = required.all { it.fileName in ready }
    // Pliki są na telefonie, ale bez znacznika weryfikacji SHA po aktualizacji aplikacji.
    val modelsUnverified = !modelsReady && required.all { it.fileName in ready || it.fileName in present }
    val undo by vm.undoForm.collectAsStateWithLifecycle()
    val idle = engine !is EngineState.Running
    var advanced by rememberSaveable { mutableStateOf(false) }
    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(vm::importJson) }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let(vm::exportForm)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Nowa piosenka", style = MaterialTheme.typography.headlineMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { importFile.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Text("Wczytaj JSON") }
                OutlinedButton(
                    onClick = { exportFile.launch(vm.jsonName(form.caption.take(40).ifBlank { "ustawienia" })) },
                    enabled = !form.simple && form.caption.isNotBlank(), modifier = Modifier.weight(1f),
                ) { Text("Zapisz JSON") }
            }
            if (undo != null) {
                TextButton(onClick = vm::undo, enabled = idle) { Text("Cofnij zmianę pól") }
            }

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(false to "Własny tekst", true to "Z opisu").forEachIndexed { i, (simple, label) ->
                    SegmentedButton(
                        selected = form.simple == simple,
                        // Teksty pisane przez model mają sens głównie po angielsku, patrz README.
                        onClick = {
                            if (form.simple != simple) vm.updateForm { it.copy(simple = simple, language = if (simple) "en" else "pl") }
                        },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }

            OutlinedTextField(
                value = form.caption,
                onValueChange = { text -> vm.updateForm { it.copy(caption = text) } },
                label = { Text(if (form.simple) "Styl, nastrój, temat" else "Styl, instrumenty, nastrój") },
                placeholder = {
                    Text(
                        if (form.simple) "np. cheerful rock about cycling through the mountains, female vocals"
                        else "np. energetic rock, female vocals, electric guitars",
                    )
                },
                minLines = 3,
                modifier = Modifier.fillMaxWidth(),
            )
            if (!form.simple) {
                OutlinedButton(
                    onClick = { vm.expand(Expand.CAPTION) }, enabled = idle && modelsReady && form.caption.isNotBlank(),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("Rozszerz opis") }
                Text(
                    "Wynik trafi w pole powyżej, razem z tempem, tonacją i metrum. Bez tego przycisku do modelu idzie dokładnie to, co wpiszesz.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            SwitchRow("Instrumentalna", "Bez wokalu", form.instrumental) { on ->
                vm.updateForm { it.copy(instrumental = on) }
            }

            if (!form.instrumental) {
                if (!form.simple) {
                    OutlinedTextField(
                        value = form.lyrics,
                        onValueChange = { text -> vm.updateForm { it.copy(lyrics = text) } },
                        label = { Text("Tekst piosenki") },
                        placeholder = { Text("[Verse]\n…\n\n[Chorus]\n…") },
                        minLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { vm.expand(Expand.LYRICS) }, enabled = idle && modelsReady && form.lyrics.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Rozszerz tekst") }
                }
                Dropdown("Język wokalu", languages, form.language) { code -> vm.updateForm { it.copy(language = code) } }
                if (form.simple) {
                    val english = form.language == "en"
                    Text(
                        if (english) "Model napisze szkic tekstu i opis, który poprawisz przed generowaniem."
                        else "Tekst pisze model, a poza angielskim zwykle wychodzi bełkot. " +
                            "Polskie słowa wpisz samodzielnie w trybie Własny tekst.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (english) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Column {
                Text("Długość: około ${formatTime(form.duration)}", style = MaterialTheme.typography.bodyLarge)
                Slider(
                    value = form.duration.toFloat(),
                    onValueChange = { v -> vm.updateForm { it.copy(duration = (v / 10).roundToInt() * 10) } },
                    valueRange = MainViewModel.MIN_DURATION.toFloat()..MainViewModel.MAX_DURATION.toFloat(),
                )
            }

            Row(
                Modifier.fillMaxWidth().clickable { advanced = !advanced }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Więcej ustawień", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Icon(
                    if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (advanced) "Zwiń" else "Rozwiń",
                )
            }
            AnimatedVisibility(advanced) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    NumberField("Tempo (BPM)", "puste albo 0 = dobierze model", form.bpm, 3) { t -> vm.updateForm { it.copy(bpm = t) } }
                    Dropdown("Tonacja", keys, form.keyscale) { k -> vm.updateForm { it.copy(keyscale = k) } }
                    Dropdown("Metrum", meters, form.timesignature) { m -> vm.updateForm { it.copy(timesignature = m) } }
                    NumberField("Kroki syntezy", "puste albo 0 = ${settings.synth.steps}", form.steps, 3) { t -> vm.updateForm { it.copy(steps = t) } }
                    NumberField("Seed", "puste = losowy", form.seed, 10) { t -> vm.updateForm { it.copy(seed = t) } }
                }
            }
        }

        if (!form.simple && form.audioCodes.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Kompozycja z pliku (${formatTime(form.audioCodes.size / 5)}). Zmiana tekstu i długości jej nie przebuduje.",
                    Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = { vm.updateForm { it.copy(audioCodes = emptyList()) } }) { Text("Ułóż nową") }
            }
        }
        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            when (val state = engine) {
                is EngineState.Running -> ProgressCard(state, vm)
                is EngineState.Failed -> ErrorCard(state.message, vm::dismissEngine, openModels)
                else -> if (modelsReady) {
                    Button(onClick = vm::generate, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        Text(if (form.simple) "Ułóż piosenkę" else "Generuj", style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    Button(onClick = openModels, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        Text(
                            if (modelsUnverified) "Zweryfikuj modele" else "Najpierw pobierz modele",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(state: EngineState.Running, vm: MainViewModel) {
    val progress = state.progress
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row {
                Text(
                    when {
                        state.cancelling -> "Przerywanie…"
                        progress == null -> "Uruchamianie silnika"
                        else -> "Zostało ${EngineService.formatDuration(progress.remainingMs)}"
                    },
                    Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                )
                if (progress != null) {
                    Text("${(progress.fraction * 100).toInt()}%", style = MaterialTheme.typography.titleMedium)
                }
            }
            if (progress == null) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator({ progress.fraction }, Modifier.fillMaxWidth())
                Text(
                    "Minęło ${EngineService.formatDuration(progress.elapsedMs)}, razem około " +
                        EngineService.formatDuration(progress.elapsedMs + progress.remainingMs),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                progress.stages.forEach { StageRow(it) }
            }
            val ram by vm.ram.collectAsStateWithLifecycle()
            val peak by vm.ramPeak.collectAsStateWithLifecycle()
            Text(
                "RAM: ${formatBytes(ram.usedBytes)} z ${formatBytes(ram.totalBytes)}" +
                    (peak?.let { ", szczyt ${formatBytes(it.peakBytes)}" } ?: ""),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = vm::cancel, enabled = !state.cancelling, modifier = Modifier.fillMaxWidth()) {
                Text(if (state.cancelling) "Przerywanie, najwyżej 5 s" else "Przerwij")
            }
        }
    }
}

@Composable
private fun StageRow(p: StageProgress) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Row {
            Text(
                p.stage.label, Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium, color = if (p.active) MaterialTheme.colorScheme.onSurface else muted,
            )
            Text(
                when {
                    p.done -> "gotowe, ${EngineService.formatDuration(p.elapsedMs)}"
                    p.active -> "zostało ${EngineService.formatDuration(p.remainingMs)}"
                    else -> "około ${EngineService.formatDuration(p.remainingMs)}"
                },
                style = MaterialTheme.typography.bodyMedium, color = if (p.active) MaterialTheme.colorScheme.onSurface else muted,
            )
        }
        if (p.active) LinearProgressIndicator({ p.fraction }, Modifier.fillMaxWidth().padding(top = 4.dp))
    }
}

@Composable
private fun ErrorCard(message: String, dismiss: () -> Unit, openModels: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Nie udało się wygenerować", style = MaterialTheme.typography.titleMedium)
            Text(message, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { dismiss(); openModels() }) { Text("Pokaż log") }
                TextButton(onClick = dismiss) { Text("Zamknij") }
            }
        }
    }
}

@Composable
private fun NumberField(label: String, hint: String, value: String, maxLength: Int, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.filter(Char::isDigit).take(maxLength)) },
        label = { Text(label) },
        placeholder = { Text(hint) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth(),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Dropdown(label: String, options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { open = it }) {
        OutlinedTextField(
            value = options.firstOrNull { it.first == selected }?.second ?: selected,
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(open) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (value, text) ->
                DropdownMenuItem(text = { Text(text) }, onClick = { onSelect(value); open = false })
            }
        }
    }
}

@Composable
fun SwitchRow(title: String, note: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

fun formatTime(seconds: Int) = "%d:%02d".format(seconds / 60, seconds % 60)
