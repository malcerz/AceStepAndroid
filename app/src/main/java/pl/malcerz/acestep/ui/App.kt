package pl.malcerz.acestep.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Icon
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import pl.malcerz.acestep.MainViewModel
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
    Create("Twórz", Icons.Rounded.AutoAwesome),
    Songs("Piosenki", Icons.Rounded.LibraryMusic),
    Models("Modele", Icons.Rounded.Memory),
}

@Composable
fun AceStepApp(vm: MainViewModel = viewModel()) {
    var tab by rememberSaveable { mutableStateOf(Tab.Create) }
    val snackbar = remember { SnackbarHostState() }
    val message by vm.message.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()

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
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                Tab.Create -> CreateScreen(vm, openModels = { tab = Tab.Models })
                Tab.Songs -> SongsScreen(vm, reuse = { vm.reuse(it); tab = Tab.Create })
                Tab.Models -> ModelsScreen(vm)
            }
        }
    }
}
