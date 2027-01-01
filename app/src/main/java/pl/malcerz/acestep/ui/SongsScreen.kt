package pl.malcerz.acestep.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pl.malcerz.acestep.MainViewModel
import pl.malcerz.acestep.Playback
import pl.malcerz.acestep.data.Song
import pl.malcerz.acestep.data.formatBytes

@Composable
fun SongsScreen(vm: MainViewModel, reuse: (Song) -> Unit) {
    val songs by vm.songs.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    var details by remember { mutableStateOf<Song?>(null) }
    var deleting by remember { mutableStateOf<Song?>(null) }
    val context = LocalContext.current
    // Zapisane, bo system może odtworzyć ekran, gdy otwarte jest okno wyboru pliku.
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    val exportFile = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val song = vm.songs.value.firstOrNull { it.id == exporting }
        exporting = null
        if (uri != null && song != null) vm.exportSong(song, uri)
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item { Text("Piosenki", style = MaterialTheme.typography.headlineMedium) }
        if (songs.isEmpty()) {
            item {
                Text(
                    "Tu pojawią się wygenerowane utwory. Zacznij od karty Twórz.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        items(songs, key = { it.id }) { song ->
            SongCard(
                song, playback?.takeIf { it.songId == song.id },
                onPlay = { vm.togglePlay(song) },
                onSeek = vm::seek,
                onDetails = { details = song },
                onReuse = { reuse(song) },
                onShare = {
                    val send = Intent(Intent.ACTION_SEND).setType("audio/x-wav")
                        .putExtra(Intent.EXTRA_STREAM, vm.shareUri(song))
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    context.startActivity(Intent.createChooser(send, "Udostępnij piosenkę"))
                },
                onExport = { vm.export(song) },
                onExportJson = { exporting = song.id; exportFile.launch(vm.jsonName(song.title)) },
                onDelete = { deleting = song },
            )
        }
    }

    details?.let { song ->
        AlertDialog(
            onDismissRequest = { details = null },
            confirmButton = { TextButton(onClick = { details = null }) { Text("Zamknij") } },
            title = { Text(song.title) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        listOfNotNull(
                            song.bpm.takeIf { it > 0 }?.let { "$it BPM" },
                            song.keyscale.ifBlank { null },
                            song.timesignature.takeIf { it > 0 }?.let { if (it == 6) "6/8" else "$it/4" },
                            "seed ${song.seed}",
                            song.steps.takeIf { it > 0 }?.let { "$it kroków" },
                            song.backend.ifBlank { null },
                            song.models.ifBlank { null },
                        ).joinToString(", "),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (song.ramPeakBytes > 0) {
                        Text(
                            "RAM: szczyt ${formatBytes(song.ramPeakBytes)}, w tym generowanie ${formatBytes(song.ramGrowthBytes)}",
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (song.caption.isNotBlank()) Text(song.caption)
                    if (song.lyrics.isNotBlank()) Text(song.lyrics)
                }
            },
        )
    }
    deleting?.let { song ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Usunąć piosenkę?") },
            text = { Text("„${song.title}” zniknie z aplikacji. Kopia w folderze Music, jeśli ją masz, zostanie.") },
            confirmButton = { TextButton(onClick = { vm.delete(song); deleting = null }) { Text("Usuń") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Anuluj") } },
        )
    }
}

@Composable
private fun SongCard(
    song: Song, playback: Playback?,
    onPlay: () -> Unit, onSeek: (Int) -> Unit, onDetails: () -> Unit, onReuse: () -> Unit,
    onShare: () -> Unit, onExport: () -> Unit, onExportJson: () -> Unit, onDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    val playing = playback?.playing == true
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilledIconButton(onClick = onPlay) {
                    Icon(
                        if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = if (playing) "Pauza" else "Odtwórz",
                    )
                }
                Column(Modifier.weight(1f).clickable(onClick = onDetails).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    Text(song.title, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${formatTime(song.durationSeconds)}, powstała w ${formatTime(song.generationSeconds)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box {
                    IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, contentDescription = "Więcej") }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        @Composable
                        fun entry(text: String, action: () -> Unit) =
                            DropdownMenuItem(text = { Text(text) }, onClick = { menu = false; action() })
                        entry("Tekst i szczegóły", onDetails)
                        entry("Użyj tych ustawień", onReuse)
                        entry("Udostępnij", onShare)
                        entry("Zapisz w Muzyce", onExport)
                        entry("Zapisz ustawienia (JSON)", onExportJson)
                        entry("Usuń", onDelete)
                    }
                }
            }
            if (playback != null) {
                Slider(
                    value = playback.positionMs.toFloat(),
                    onValueChange = { onSeek(it.toInt()) },
                    valueRange = 0f..playback.durationMs.coerceAtLeast(1).toFloat(),
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
        }
    }
}
