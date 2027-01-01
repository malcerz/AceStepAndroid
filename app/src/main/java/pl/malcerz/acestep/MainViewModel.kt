package pl.malcerz.acestep

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.os.SystemClock
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.malcerz.acestep.data.DownloadService
import pl.malcerz.acestep.data.DownloadState
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.Ram
import pl.malcerz.acestep.data.RamPeak
import pl.malcerz.acestep.data.Song
import pl.malcerz.acestep.data.SongStore
import pl.malcerz.acestep.data.UpdateState
import pl.malcerz.acestep.data.Updater
import pl.malcerz.acestep.engine.Backend
import pl.malcerz.acestep.engine.EngineClient
import pl.malcerz.acestep.engine.EngineService
import pl.malcerz.acestep.engine.EngineState
import pl.malcerz.acestep.engine.GenerationRequest

data class Form(
    /** true: LM sam pisze tekst i aranżację na podstawie krótkiego opisu. */
    val simple: Boolean = false,
    val instrumental: Boolean = false,
    val caption: String = "",
    val lyrics: String = "",
    val language: String = "pl",
    val duration: Int = 60,
    val bpm: String = "",
    val keyscale: String = "",
    val seed: String = "",
)

data class Settings(
    val backend: Backend = Backend.NPU,
    val largeLm: Boolean = true,
    val xlDit: Boolean = false,
    val keepLoaded: Boolean = false,
)

data class Playback(val songId: String, val playing: Boolean, val positionMs: Int, val durationMs: Int)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val songStore = SongStore(app)
    private val models = ModelStore(app)
    private val client = EngineClient(app)

    val engine: StateFlow<EngineState> = client.state
    val download: StateFlow<DownloadState> = DownloadService.state
    val update: StateFlow<UpdateState> = Updater.state
    val version: String = Updater.installedVersion(app)

    private val _form = MutableStateFlow(
        Form(
            simple = prefs.getBoolean("simple", false),
            instrumental = prefs.getBoolean("instrumental", false),
            caption = prefs.getString("caption", "").orEmpty(),
            lyrics = prefs.getString("lyrics", "").orEmpty(),
            language = prefs.getString("language", "pl").orEmpty(),
            duration = prefs.getInt("duration", 60),
        ),
    )
    val form: StateFlow<Form> = _form

    private val _settings = MutableStateFlow(
        Settings(
            backend = Backend.entries.firstOrNull { it.name == prefs.getString("backend", null) } ?: Backend.NPU,
            largeLm = prefs.getBoolean("largeLm", true),
            xlDit = prefs.getBoolean("xlDit", false),
            keepLoaded = prefs.getBoolean("keepLoaded", false),
        ),
    )
    val settings: StateFlow<Settings> = _settings

    private val _songs = MutableStateFlow<List<Song>>(emptyList())
    val songs: StateFlow<List<Song>> = _songs

    private val _readyModels = MutableStateFlow<Set<String>>(emptySet())
    val readyModels: StateFlow<Set<String>> = _readyModels

    /** Modele z wersji 0.1.0 czekające na przeniesienie do Modele/Music. */
    private val _legacyModels = MutableStateFlow<Set<String>>(emptySet())
    val legacyModels: StateFlow<Set<String>> = _legacyModels

    private val _storageAccess = MutableStateFlow(models.hasAccess())
    val storageAccess: StateFlow<Boolean> = _storageAccess

    private val _playback = MutableStateFlow<Playback?>(null)
    val playback: StateFlow<Playback?> = _playback

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    /** elapsedRealtime startu bieżącego zadania, do licznika czasu. */
    private val _startedAt = MutableStateFlow(0L)
    val startedAt: StateFlow<Long> = _startedAt

    private val _ram = MutableStateFlow(Ram.read(app))
    val ram: StateFlow<Ram> = _ram

    /** Pomiar bieżącego albo ostatniego generowania. */
    private val _ramPeak = MutableStateFlow<RamPeak?>(null)
    val ramPeak: StateFlow<RamPeak?> = _ramPeak

    private var player: MediaPlayer? = null

    init {
        refresh()
        client.attachIfRunning()
        viewModelScope.launch {
            var wasRunning = false
            engine.collect { state ->
                val running = state is EngineState.Running
                if (running && !wasRunning) {
                    _startedAt.value = SystemClock.elapsedRealtime()
                    _ramPeak.value = RamPeak.from(Ram.read(app))
                }
                wasRunning = running
                if (!running) refreshSongs()
            }
        }
        viewModelScope.launch { download.collect { if (it !is DownloadState.Running) refreshModels() } }
        viewModelScope.launch {
            while (true) {
                val now = Ram.read(app)
                _ram.value = now
                if (engine.value is EngineState.Running) _ramPeak.update { it?.with(now) }
                delay(1000)
            }
        }
        viewModelScope.launch {
            while (true) {
                delay(250)
                val p = player
                val current = _playback.value
                if (p != null && current?.playing == true) _playback.value = current.copy(positionMs = p.currentPosition)
            }
        }
    }

    fun refresh() {
        refreshSongs()
        refreshModels()
    }

    private fun refreshSongs() {
        viewModelScope.launch { _songs.value = withContext(Dispatchers.IO) { songStore.list() } }
    }

    /** Także po powrocie z ustawień systemowych albo menedżera plików. */
    fun refreshModels() {
        _storageAccess.value = models.hasAccess()
        _legacyModels.value = ModelStore.ALL.filter(models::isLegacy).map { it.fileName }.toSet()
        _readyModels.value = ModelStore.ALL.filter(models::isReady).map { it.fileName }.toSet()
    }

    fun updateForm(change: (Form) -> Form) {
        _form.update(change)
        val f = _form.value
        prefs.edit {
            putBoolean("simple", f.simple)
            putBoolean("instrumental", f.instrumental)
            putString("caption", f.caption)
            putString("lyrics", f.lyrics)
            putString("language", f.language)
            putInt("duration", f.duration)
        }
    }

    fun updateSettings(change: (Settings) -> Settings) {
        val before = _settings.value
        _settings.update(change)
        val s = _settings.value
        prefs.edit {
            putString("backend", s.backend.name)
            putBoolean("largeLm", s.largeLm)
            putBoolean("xlDit", s.xlDit)
            putBoolean("keepLoaded", s.keepLoaded)
        }
        if (before.keepLoaded && s != before) client.release()
    }

    fun generate() {
        val f = _form.value
        val s = _settings.value
        if (f.caption.isBlank()) return show("Opisz najpierw, jaka ma być muzyka.")
        val ownLyrics = !f.simple && !f.instrumental
        if (ownLyrics && f.lyrics.isBlank()) return show("Wpisz tekst piosenki albo włącz tryb instrumentalny.")
        if (!models.hasAccess()) return show("Najpierw zezwól na dostęp do plików na karcie Modele.")
        if (models.missing(s.largeLm, s.xlDit).isNotEmpty()) return show("Najpierw pobierz modele na karcie Modele.")
        stopPlayback()
        client.generate(
            GenerationRequest(
                caption = f.caption.trim(),
                lyrics = when {
                    f.instrumental -> GenerationRequest.INSTRUMENTAL
                    f.simple -> ""
                    else -> f.lyrics.trim()
                },
                language = if (f.instrumental) "" else f.language,
                keyscale = f.keyscale,
                durationSeconds = f.duration,
                bpm = f.bpm.toIntOrNull()?.coerceIn(30, 300) ?: 0,
                seed = f.seed.toLongOrNull()?.takeIf { it in 0..0xFFFFFFFFL } ?: -1,
                simpleMode = f.simple,
                backend = s.backend,
                largeLm = s.largeLm,
                xlDit = s.xlDit,
                keepLoaded = s.keepLoaded,
            ),
        )
    }

    fun cancel() = client.cancel()
    fun dismissEngine() = client.dismiss()

    fun startDownload() = _settings.value.let { DownloadService.start(getApplication(), it.largeLm, it.xlDit) }
    fun stopDownload() = DownloadService.stop(getApplication())
    fun deleteModel(spec: ModelStore.Spec) {
        models.delete(spec)
        refreshModels()
    }

    /** Ciche sprawdzenie po otwarciu aplikacji; [manual] pokazuje też brak nowości i błędy. */
    fun checkUpdate(manual: Boolean) {
        viewModelScope.launch {
            try {
                val found = Updater.check(getApplication(), force = manual)
                if (manual && !found) show("Masz najnowszą wersję ($version).")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (manual) show("Nie udało się sprawdzić aktualizacji: ${e.message}")
            }
        }
    }

    fun installUpdate() {
        // Instalacja zamyka aplikację razem z procesem silnika.
        if (engine.value is EngineState.Running) return show("Poczekaj, aż skończy się generowanie.")
        if (download.value is DownloadState.Running) return show("Poczekaj, aż skończy się praca na modelach, albo ją wstrzymaj.")
        viewModelScope.launch { Updater.install(getApplication()) }
    }

    fun togglePlay(song: Song) {
        val p = player
        val current = _playback.value
        if (p != null && current?.songId == song.id) {
            if (current.playing) p.pause() else p.start()
            _playback.value = current.copy(playing = !current.playing)
            return
        }
        stopPlayback()
        try {
            player = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build(),
                )
                setDataSource(songStore.audio(song).path)
                prepare()
                setOnCompletionListener { _playback.update { it?.copy(playing = false, positionMs = 0) } }
                start()
                _playback.value = Playback(song.id, true, 0, duration)
            }
        } catch (e: Exception) {
            stopPlayback()
            show("Nie można odtworzyć: ${e.message}")
        }
    }

    fun seek(positionMs: Int) {
        player?.seekTo(positionMs)
        _playback.update { it?.copy(positionMs = positionMs) }
    }

    private fun stopPlayback() {
        player?.release()
        player = null
        _playback.value = null
    }

    fun delete(song: Song) {
        if (_playback.value?.songId == song.id) stopPlayback()
        songStore.delete(song)
        refreshSongs()
    }

    fun export(song: Song) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { songStore.exportToMusic(song) } }
            show(result.fold({ "Zapisano w folderze Music/AceStep." }, { "Zapis nie powiódł się: ${it.message}" }))
        }
    }

    fun shareUri(song: Song) = songStore.shareUri(song)

    fun reuse(song: Song) = updateForm {
        val instrumental = song.lyrics.trim().equals(GenerationRequest.INSTRUMENTAL, ignoreCase = true)
        it.copy(
            simple = false, instrumental = instrumental,
            caption = song.caption.ifBlank { song.prompt },
            lyrics = if (instrumental) "" else song.lyrics,
            language = song.language.ifBlank { it.language },
            duration = song.durationSeconds.coerceIn(MIN_DURATION, MAX_DURATION),
            bpm = if (song.bpm > 0) song.bpm.toString() else "",
            keyscale = song.keyscale, seed = song.seed.toString(),
        )
    }

    fun logFile() = EngineService.logFile(getApplication())
    suspend fun readLog(): String = withContext(Dispatchers.IO) {
        logFile().takeIf { it.exists() }?.readText()?.takeLast(LOG_CHARS).orEmpty()
    }

    fun show(text: String) { _message.value = text }
    fun messageShown() { _message.value = null }

    override fun onCleared() {
        stopPlayback()
        // Trwające generowanie działa dalej w usłudze na pierwszym planie.
        client.detach()
    }

    companion object {
        const val MIN_DURATION = 10
        const val MAX_DURATION = 240
        private const val LOG_CHARS = 40_000
    }
}
