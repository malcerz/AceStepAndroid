package pl.malcerz.acestep.ui

import android.os.SystemClock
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.formatBytes
import pl.malcerz.acestep.engine.EngineService
import pl.malcerz.acestep.engine.EngineState
import kotlin.math.roundToInt

private val languages = listOf(
    "pl" to "Polski", "en" to "Angielski", "es" to "Hiszpański", "de" to "Niemiecki", "fr" to "Francuski",
    "it" to "Włoski", "pt" to "Portugalski", "uk" to "Ukraiński", "ja" to "Japoński", "ko" to "Koreański",
    "" to "Niech model wybierze",
)

private val keys = listOf("" to "Dowolna") +
    listOf("C", "C#", "D", "Eb", "E", "F", "F#", "G", "Ab", "A", "Bb", "B")
        .flatMap { listOf("$it major" to "$it-dur", "$it minor" to "$it-moll") }

@Composable
fun CreateScreen(vm: MainViewModel, openModels: () -> Unit) {
    val form by vm.form.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val ready by vm.readyModels.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val modelsReady = ModelStore.required(settings.largeLm, settings.xlDit).all { it.fileName in ready }
    var advanced by rememberSaveable { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().imePadding()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text("Nowa piosenka", style = MaterialTheme.typography.headlineMedium)

            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf(false to "Własny tekst", true to "Z opisu").forEachIndexed { i, (simple, label) ->
                    SegmentedButton(
                        selected = form.simple == simple,
                        // Teksty pisane przez model mają sens głównie po angielsku, patrz README.
                        onClick = { vm.updateForm { it.copy(simple = simple, language = if (simple) "en" else "pl") } },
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
                }
                Dropdown("Język wokalu", languages, form.language) { code -> vm.updateForm { it.copy(language = code) } }
                if (form.simple) {
                    val english = form.language == "en"
                    Text(
                        if (english) "Tekst pisze model i luźno trzyma się tematu."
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
                    NumberField("Tempo (BPM)", "puste = dobierze model", form.bpm, 3) { t -> vm.updateForm { it.copy(bpm = t) } }
                    Dropdown("Tonacja", keys, form.keyscale) { k -> vm.updateForm { it.copy(keyscale = k) } }
                    NumberField("Seed", "puste = losowy", form.seed, 10) { t -> vm.updateForm { it.copy(seed = t) } }
                }
            }
        }

        Column(Modifier.fillMaxWidth().padding(16.dp)) {
            when (val state = engine) {
                is EngineState.Running -> ProgressCard(state, vm)
                is EngineState.Failed -> ErrorCard(state.message, vm::dismissEngine, openModels)
                else -> if (modelsReady) {
                    Button(onClick = vm::generate, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        Text("Generuj", style = MaterialTheme.typography.titleMedium)
                    }
                } else {
                    Button(onClick = openModels, modifier = Modifier.fillMaxWidth().height(56.dp)) {
                        Text("Najpierw pobierz modele", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(state: EngineState.Running, vm: MainViewModel) {
    val startedAt by vm.startedAt.collectAsStateWithLifecycle()
    var elapsed by remember { mutableIntStateOf(0) }
    var cancelling by remember { mutableStateOf(false) }
    LaunchedEffect(startedAt) {
        while (true) {
            if (startedAt > 0) elapsed = ((SystemClock.elapsedRealtime() - startedAt) / 1000).toInt()
            delay(500)
        }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row {
                Text(
                    if (cancelling) "Anulowanie po bieżącym kroku" else EngineService.stageLabel(state.stage),
                    Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                )
                Text(formatTime(elapsed), style = MaterialTheme.typography.titleMedium)
            }
            if (state.total > 1) {
                LinearProgressIndicator(
                    progress = { (state.step.toFloat() / state.total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            val ram by vm.ram.collectAsStateWithLifecycle()
            val peak by vm.ramPeak.collectAsStateWithLifecycle()
            Text(
                "RAM: ${formatBytes(ram.usedBytes)} z ${formatBytes(ram.totalBytes)}" +
                    (peak?.let { ", szczyt ${formatBytes(it.peakBytes)}" } ?: ""),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(
                onClick = { cancelling = true; vm.cancel() },
                enabled = !cancelling,
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Anuluj") }
        }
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
