package pl.malcerz.acestep.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.data.Update
import pl.malcerz.acestep.data.UpdateState
import pl.malcerz.acestep.data.formatBytes
import pl.malcerz.acestep.engine.EngineState

private val colors = darkColorScheme(
    primary = Color(0xFFF2C14E),
    onPrimary = Color(0xFF2B2000),
    primaryContainer = Color(0xFF4A3A0C),
    onPrimaryContainer = Color(0xFFFFE7AD),
    secondary = Color(0xFF8FCFB0),
    onSecondary = Color(0xFF07291A),
    secondaryContainer = Color(0xFF1F4234),
    onSecondaryContainer = Color(0xFFCDEFDD),
    background = Color(0xFF111412),
    onBackground = Color(0xFFE6EAE6),
    surface = Color(0xFF111412),
    onSurface = Color(0xFFE6EAE6),
    surfaceVariant = Color(0xFF262C28),
    onSurfaceVariant = Color(0xFFB9C2BB),
    surfaceContainer = Color(0xFF1A1F1C),
    surfaceContainerLow = Color(0xFF171B19),
    surfaceContainerHigh = Color(0xFF222824),
    surfaceContainerHighest = Color(0xFF2A312C),
    errorContainer = Color(0xFF4A2320),
    onErrorContainer = Color(0xFFFFDAD5),
    outline = Color(0xFF7D877F),
    outlineVariant = Color(0xFF3A423C),
)

@Composable
fun AceStepTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = colors, content = content)

private enum class Tab(val label: String, val icon: ImageVector) {
    // Asystent pierwszy i domyślny; Twórz zostaje pełnoprawnym trybem ręcznym.
    Assistant("Asystent", Icons.Rounded.SmartToy),
    Create("Twórz", Icons.Rounded.AutoAwesome),
    Songs("Piosenki", Icons.Rounded.LibraryMusic),
    Models("Modele", Icons.Rounded.Memory),
}

@Composable
fun AceStepApp(vm: MainViewModel = viewModel()) {
    var tab by rememberSaveable { mutableStateOf(Tab.Assistant) }
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val openCreateTab by vm.openCreateTab.collectAsStateWithLifecycle()

    val update by vm.update.collectAsStateWithLifecycle()

    LifecycleResumeEffect(Unit) {
        vm.checkUpdate(manual = false)
        onPauseOrDispose {}
    }
    LaunchedEffect(message) {
        message?.let {
            snackbar.showSnackbar(it)
            vm.messageShown()
        }
    }
    LaunchedEffect(engine) {
        if (engine is EngineState.Done) {
            vm.dismissEngine()
            tab = Tab.Songs
        }
    }
    // Zatwierdzony projekt asystenta ląduje w formularzu Twórz; licznik rośnie
    // raz na zatwierdzenie, więc efekt nie przełącza zakładki przy rotacji.
    LaunchedEffect(openCreateTab) {
        if (openCreateTab > 0) tab = Tab.Create
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar {
                Tab.entries.forEach {
                    NavigationBarItem(
                        selected = tab == it,
                        onClick = { tab = it },
                        icon = { Icon(it.icon, contentDescription = null) },
                        label = { Text(it.label) },
                    )
                }
            }
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            UpdateCard(update, vm::installUpdate)
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (tab) {
                    Tab.Assistant -> AssistantScreen(vm)
                    Tab.Create -> CreateScreen(vm, openModels = { tab = Tab.Models })
                    Tab.Songs -> SongsScreen(vm, reuse = { vm.reuse(it); tab = Tab.Create })
                    Tab.Models -> ModelsScreen(vm)
                }
            }
        }
    }
}

@Composable
private fun UpdateCard(state: UpdateState, install: () -> Unit) {
    val update: Update = when (state) {
        UpdateState.None -> return
        is UpdateState.Available -> state.update
        is UpdateState.Downloading -> state.update
        is UpdateState.Installing -> state.update
    }
    Card(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Nowa wersja ${update.version}", style = MaterialTheme.typography.titleMedium)
            if (state is UpdateState.Downloading) {
                Text("Pobieranie: ${formatBytes(state.doneBytes)} z ${formatBytes(update.bytes)}")
                LinearProgressIndicator(
                    { if (update.bytes > 0) state.doneBytes.toFloat() / update.bytes else 0f }, Modifier.fillMaxWidth(),
                )
            } else {
                val error = (state as? UpdateState.Available)?.error
                if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
                Text(
                    if (state is UpdateState.Installing) "Potwierdź instalację w oknie Androida. Aplikacja się zamknie, potem otwórz ją ponownie."
                    else "Modele i piosenki zostaną. Podczas instalacji aplikacja się zamknie.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Button(onClick = install, modifier = Modifier.fillMaxWidth()) {
                    Text(if (state is UpdateState.Installing) "Spróbuj ponownie" else "Zaktualizuj (${formatBytes(update.bytes)})")
                }
            }
        }
    }
}
