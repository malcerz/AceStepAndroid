package pl.malcerz.acestep

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import pl.malcerz.acestep.assistant.AssistantBackendInfo
import pl.malcerz.acestep.assistant.AssistantChat
import pl.malcerz.acestep.assistant.AssistantClient
import pl.malcerz.acestep.assistant.AssistantGenerateRequest
import pl.malcerz.acestep.assistant.AssistantModel
import pl.malcerz.acestep.assistant.AssistantModels
import pl.malcerz.acestep.assistant.AssistantProject
import pl.malcerz.acestep.assistant.AssistantProjectJson
import pl.malcerz.acestep.assistant.AssistantPrompt
import pl.malcerz.acestep.assistant.AssistantState
import pl.malcerz.acestep.assistant.AssistantStats
import pl.malcerz.acestep.assistant.ChatMessage
import pl.malcerz.acestep.assistant.ChatRole
import pl.malcerz.acestep.assistant.LyricsMode
import pl.malcerz.acestep.assistant.ProjectParseResult
import pl.malcerz.acestep.assistant.parseProject
import pl.malcerz.acestep.data.Composer
import pl.malcerz.acestep.data.DownloadService
import pl.malcerz.acestep.data.DownloadState
import pl.malcerz.acestep.data.LmSampling
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.Preset
import pl.malcerz.acestep.data.Ram
import pl.malcerz.acestep.data.RamPeak
import pl.malcerz.acestep.data.Song
import pl.malcerz.acestep.data.SongStore
import pl.malcerz.acestep.data.Synth
import pl.malcerz.acestep.data.UpdateState
import pl.malcerz.acestep.data.Updater
import pl.malcerz.acestep.engine.Backend
import pl.malcerz.acestep.engine.Composition
import pl.malcerz.acestep.engine.EngineClient
import pl.malcerz.acestep.engine.EngineState
import pl.malcerz.acestep.engine.Expand
import pl.malcerz.acestep.engine.GenerationRequest
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

data class Form(
    /** true: z krótkiego opisu kompozytor pisze całą piosenkę do edycji. */
    val simple: Boolean = false,
    val instrumental: Boolean = false,
    val caption: String = "",
    val lyrics: String = "",
    val language: String = "pl",
    val duration: Int = 60,
    val bpm: String = "",
    val keyscale: String = "",
    val seed: String = "",
    val timesignature: String = "",
    /** Puste = tyle, ile zaleca model. */
    val steps: String = "",
    val sampling: LmSampling = LmSampling(),
    /** Kompozycja wczytana z JSON; pusta = ułoży ją kompozytor. */
    val audioCodes: List<Int> = emptyList(),
)

data class Settings(
    val backend: Backend = Backend.NPU,
    val composer: Composer = Composer.MEDIUM,
    val synth: Synth = Synth.TURBO,
    val keepLoaded: Boolean = false,
)

data class Playback(val songId: String, val playing: Boolean, val positionMs: Int, val durationMs: Int)

/** Co asystent właśnie robi; jeden strumień odpowiedzi obsługuje czat albo projekt, nigdy oba. */
enum class AssistantWork { CHAT, PROJECT }

/**
 * Projekt utworu przygotowany przez asystenta, do edycji w podglądzie.
 * [errors] to walidacja wersji wygenerowanej; UI przelicza ją na bieżąco po edycji.
 * [ownLyrics] zostaje do sprawdzenia w UI, czy edytowany tekst nadal zachowuje
 * słowa użytkownika (tryb [LyricsMode.OWN]). [revision] rośnie przy każdym nowym
 * projekcie, żeby podgląd zresetował pola edycji.
 */
data class AssistantProjectState(
    val project: AssistantProject,
    val errors: List<String>,
    val mode: LyricsMode,
    val ownLyrics: String,
    val revision: Int,
)

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val songStore = SongStore(app)
    private val models = ModelStore(app)
    private val client = EngineClient(app)
    private val assistantClient = AssistantClient(app)

    /** Jeden silnik naraz: arbiter zwalnia drugi przed startem każdego z nich. */
    private val arbiter = EngineArbiter(app, client, assistantClient, models)

    val engine: StateFlow<EngineState> = client.state

    // Asystent: stan procesu, streamowana odpowiedź, statystyki i backend dla UI.
    // assistantAnswer to surowy strumień bieżącego generowania: w czacie pokazuje
    // się jako bąbelek, przy projekcie UI pokazuje tylko postęp, nigdy surowy JSON.
    val assistant: StateFlow<AssistantState> = assistantClient.state
    val assistantAnswer: StateFlow<String> = assistantClient.answer
    val assistantStats: StateFlow<AssistantStats?> = assistantClient.stats
    val assistantBackendInfo: StateFlow<AssistantBackendInfo?> = assistantClient.backendInfo
    /** Qwen3-4B pierwszy (domyślny), Bielik drugi; wybór ręczny, bez auto-doboru wg języka. */
    val assistantModels: List<AssistantModel> = AssistantModels.ALL

    /** Historia rozmowy; zapisywana w filesDir/assistant/chat.json, przetrwa restart. */
    private val _chatMessages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatMessages: StateFlow<List<ChatMessage>> = _chatMessages

    /** Bieżąca praca asystenta (CHAT = pisze odpowiedź, PROJECT = przygotowuje projekt). */
    private val _assistantWork = MutableStateFlow<AssistantWork?>(null)
    val assistantWork: StateFlow<AssistantWork?> = _assistantWork

    /** Projekt do edycji i zatwierdzenia; null, gdy żaden nie czeka. */
    private val _assistantProject = MutableStateFlow<AssistantProjectState?>(null)
    val assistantProject: StateFlow<AssistantProjectState?> = _assistantProject

    /** Komunikat o przycięciu starszych tur historii do budżetu kontekstu. */
    private val _chatTrimNotice = MutableStateFlow<String?>(null)
    val chatTrimNotice: StateFlow<String?> = _chatTrimNotice

    /**
     * Sygnał przełączenia na zakładkę Twórz po zatwierdzeniu projektu; licznik,
     * więc App.kt reaguje raz na każde zatwierdzenie, także po rotacji ekranu.
     */
    private val _openCreateTab = MutableStateFlow(0)
    val openCreateTab: StateFlow<Int> = _openCreateTab

    private val assistantDir = File(app.filesDir, "assistant")
    private val chatFile = File(assistantDir, "chat.json")
    private val projectFile = File(assistantDir, "project.json")
    private val pendingFile = File(assistantDir, "pending.json")

    /** Baza wiedzy z assetów; wczytywana raz, pusta, gdy assetu nie da się odczytać. */
    private var knowledgeCache: String? = null

    // Bieżące generowanie: rozróżnienie czat/projekt i faza, żeby kolektor stanu
    // finalizował dokładnie raz, także po podpięciu do trwającej pracy (restart UI).
    private var generationStarted = false
    private var orchestrated = false
    private var userCancelled = false
    private var pendingRequest: AssistantGenerateRequest? = null
    private var pendingMode: LyricsMode? = null
    private var pendingOwnLyrics = ""
    private var pendingAttempt = 0
    private var projectRevision = 0

    private val _selectedAssistantModel = MutableStateFlow(
        AssistantModels.byId(prefs.getString("assistantModel", null)),
    )
    val selectedAssistantModel: StateFlow<AssistantModel> = _selectedAssistantModel

    /** Id modeli asystenta gotowych do użycia (rozmiar + zweryfikowane SHA). */
    private val _readyAssistantModels = MutableStateFlow<Set<String>>(emptySet())
    val readyAssistantModels: StateFlow<Set<String>> = _readyAssistantModels

    /** Id modeli asystenta na dysku, ale bez znacznika weryfikacji SHA. */
    private val _presentAssistantModels = MutableStateFlow<Set<String>>(emptySet())
    val presentAssistantModels: StateFlow<Set<String>> = _presentAssistantModels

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
            bpm = prefs.getString("bpm", "").orEmpty(),
            keyscale = prefs.getString("keyscale", "").orEmpty(),
            seed = prefs.getString("seed", "").orEmpty(),
            timesignature = prefs.getString("timesignature", "").orEmpty(),
            steps = prefs.getString("steps", "").orEmpty(),
            sampling = LmSampling(
                temperature = prefs.getFloat("samplingTemperature", 0.85f).toDouble(),
                topP = prefs.getFloat("samplingTopP", 0.9f).toDouble(),
                topK = prefs.getInt("samplingTopK", 0),
                cfgScale = prefs.getFloat("samplingCfg", 2.0f).toDouble(),
            ),
        ),
    )
    val form: StateFlow<Form> = _form

    private val _settings = MutableStateFlow(
        Settings(
            backend = Backend.entries.firstOrNull { it.name == prefs.getString("backend", null) } ?: Backend.NPU,
            // Do wersji 0.3.0 były tu dwa przełączniki.
            composer = Composer.entries.firstOrNull { it.name == prefs.getString("composer", null) }
                ?: if (prefs.getBoolean("largeLm", true)) Composer.MEDIUM else Composer.SMALL,
            synth = Synth.entries.firstOrNull { it.name == prefs.getString("synth", null) }
                ?: if (prefs.getBoolean("xlDit", false)) Synth.XL_TURBO else Synth.TURBO,
            keepLoaded = prefs.getBoolean("keepLoaded", false),
        ),
    )
    val settings: StateFlow<Settings> = _settings

    private val _songs = MutableStateFlow<List<Song>>(emptyList())
    val songs: StateFlow<List<Song>> = _songs

    private val _readyModels = MutableStateFlow<Set<String>>(emptySet())
    val readyModels: StateFlow<Set<String>> = _readyModels

    /** Pliki o właściwym rozmiarze, ale bez znacznika weryfikacji SHA (np. sprzed aktualizacji). */
    private val _presentModels = MutableStateFlow<Set<String>>(emptySet())
    val presentModels: StateFlow<Set<String>> = _presentModels

    val socModel: String = Build.SOC_MODEL.orEmpty()

    /** Backend NPU jest zbudowany tylko dla Hexagona v81 ze Snapdragona 8 Gen 5. */
    val npuSupported: Boolean = socModel.equals(SUPPORTED_SOC, ignoreCase = true)

    /** Modele z wersji 0.1.0 czekające na przeniesienie do Modele/Music. */
    private val _legacyModels = MutableStateFlow<Set<String>>(emptySet())
    val legacyModels: StateFlow<Set<String>> = _legacyModels

    private val _storageAccess = MutableStateFlow(models.hasAccess())
    val storageAccess: StateFlow<Boolean> = _storageAccess

    private val _playback = MutableStateFlow<Playback?>(null)
    val playback: StateFlow<Playback?> = _playback

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    /** Formularz sprzed ostatniego rozszerzenia albo wczytania pliku. */
    private val _undo = MutableStateFlow<Form?>(null)
    val undoForm: StateFlow<Form?> = _undo

    private val _ram = MutableStateFlow(Ram.read(app))
    val ram: StateFlow<Ram> = _ram

    /** Pomiar bieżącego albo ostatniego generowania. */
    private val _ramPeak = MutableStateFlow<RamPeak?>(null)
    val ramPeak: StateFlow<RamPeak?> = _ramPeak

    private var player: MediaPlayer? = null

    /** Formularz z chwili wysłania rozszerzenia; pola zmienione w trakcie nie są nadpisywane wynikiem. */
    private var expandBase: Form? = null

    /** Konfiguracja ostatniego zlecenia; ciepły proces z tą samą konfiguracją nie liczy się podwójnie w RAM. */
    private var lastConfig: String? = null

    /** Trwa zwalnianie asystenta przez arbitra przed startem muzyki. */
    private var startingMusic = false

    init {
        refresh()
        // Historia i niedokończona praca asystenta z dysku, zanim podepniemy się
        // do trwającego generowania: finalizacja po restarcie UI potrzebuje obu,
        // a streamowana odpowiedź nie może zdublować wiadomości z historii.
        loadAssistantChat()
        val restoredWork = restorePendingWork()
        client.attachIfRunning()
        assistantClient.attachIfRunning()
        viewModelScope.launch { assistant.collect { onAssistantState(it) } }
        if (restoredWork) {
            // Podpięcie do usługi jest asynchroniczne; dopiero gdy po chwili stan
            // nadal jest Idle, praca naprawdę zginęła razem z poprzednim UI
            // (generowanie skończyło się albo proces umarł, gdy nas nie było).
            viewModelScope.launch {
                delay(ATTACH_GRACE_MS)
                if (_assistantWork.value != null && !generationStarted && !orchestrated &&
                    assistant.value is AssistantState.Idle
                ) {
                    abortWork(
                        if (_assistantWork.value == AssistantWork.PROJECT) {
                            "Poprzednie przygotowanie projektu nie dokończyło się. " +
                                "Rozmowa została w historii — przygotuj projekt jeszcze raz."
                        } else {
                            "Poprzednia odpowiedź asystenta nie dokończyła się. " +
                                "Wiadomość została w historii — dotknij Ponów, żeby spróbować jeszcze raz."
                        },
                    )
                }
            }
        }
        viewModelScope.launch {
            var wasRunning = false
            engine.collect { state ->
                val running = state is EngineState.Running
                if (running && !wasRunning) {
                    _ramPeak.value = RamPeak.from(Ram.read(app))
                }
                wasRunning = running
                if (state is EngineState.Composed) {
                    apply(state.result)
                    client.dismiss()
                }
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
        _presentModels.value = ModelStore.ALL.filter { models.isPresent(it) && !models.isReady(it) }
            .map { it.fileName }.toSet()
        _readyAssistantModels.value = AssistantModels.ALL.filter { models.isReady(it.spec) }
            .map { it.id }.toSet()
        _presentAssistantModels.value = AssistantModels.ALL
            .filter { models.isPresent(it.spec) && !models.isReady(it.spec) }
            .map { it.id }.toSet()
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
            putString("bpm", f.bpm)
            putString("keyscale", f.keyscale)
            putString("seed", f.seed)
            putString("timesignature", f.timesignature)
            putString("steps", f.steps)
            putFloat("samplingTemperature", f.sampling.temperature.toFloat())
            putFloat("samplingTopP", f.sampling.topP.toFloat())
            putInt("samplingTopK", f.sampling.topK)
            putFloat("samplingCfg", f.sampling.cfgScale.toFloat())
        }
    }

    fun updateSettings(change: (Settings) -> Settings) {
        val before = _settings.value
        _settings.update(change)
        val s = _settings.value
        prefs.edit {
            putString("backend", s.backend.name)
            putString("composer", s.composer.name)
            putString("synth", s.synth.name)
            putBoolean("keepLoaded", s.keepLoaded)
        }
        if (before.keepLoaded && s != before) client.release()
    }

    fun generate() {
        val f = _form.value
        if (f.simple) return expand(Expand.SONG)
        if (f.caption.isBlank()) return show("Opisz najpierw, jaka ma być muzyka.")
        if (!f.instrumental && f.lyrics.isBlank()) return show("Wpisz tekst piosenki albo włącz tryb instrumentalny.")
        start(null)
    }

    /** Kompozytor pisze tekst do pól formularza; utwór powstaje dopiero po dotknięciu Generuj. */
    fun expand(target: Expand) {
        val f = _form.value
        if (f.caption.isBlank() && (target != Expand.LYRICS || f.lyrics.isBlank())) {
            return show("Najpierw wpisz krótki opis.")
        }
        start(target)
    }

    private fun start(expand: Expand?) {
        val f = _form.value
        val s = _settings.value
        if (!models.hasAccess()) return show("Najpierw zezwól na dostęp do plików na karcie Modele.")
        val missing = models.missing(s.composer, s.synth)
        if (missing.isNotEmpty()) {
            return show(
                if (missing.all { models.isPresent(it) }) {
                    "Modele są na telefonie, ale po aktualizacji trzeba je zweryfikować. " +
                        "Na karcie Modele dotknij „Zweryfikuj modele” — bez ponownego pobierania."
                } else {
                    "Najpierw pobierz modele na karcie Modele."
                },
            )
        }
        val thermal = getApplication<Application>().getSystemService(PowerManager::class.java).currentThermalStatus
        if (thermal >= PowerManager.THERMAL_STATUS_SEVERE) {
            return show("Telefon jest mocno nagrzany, więc nie startuję generowania. Poczekaj, aż ostygnie.")
        }
        // Arbiter: przed generowaniem muzyki asystent musi zwolnić NPU i RAM.
        // Pomiar pamięci dopiero po tym, bo jego model liczy się wtedy jako wolny.
        if (startingMusic) return
        startingMusic = true
        viewModelScope.launch {
            try {
                when (val result = arbiter.prepareForMusic()) {
                    is ArbiterResult.Rejected -> show(result.message)
                    ArbiterResult.Ok -> startChecked(expand, f, s)
                }
            } finally {
                startingMusic = false
            }
        }
    }

    /** Start po zwolnieniu asystenta przez arbitra; [f] i [s] z chwili dotknięcia Generuj. */
    private fun startChecked(expand: Expand?, f: Form, s: Settings) {
        if (!enoughMemory(s)) return
        stopPlayback()
        if (expand != null) expandBase = f
        val keepLoaded = s.keepLoaded && fitsInMemory(s)
        lastConfig = "${s.backend}/${s.composer}/${s.synth}/$keepLoaded"
        client.generate(
            GenerationRequest(
                caption = if (expand == null) f.caption else f.caption.trim(),
                lyrics = when {
                    f.instrumental -> GenerationRequest.INSTRUMENTAL
                    expand == Expand.SONG -> ""
                    expand == null -> f.lyrics
                    else -> f.lyrics.trim()
                },
                language = if (f.instrumental) "" else f.language,
                keyscale = f.keyscale,
                timesignature = f.timesignature,
                durationSeconds = f.duration,
                // 0 znaczy to samo co puste pole: tempo dobierze model.
                bpm = f.bpm.toIntOrNull()?.takeIf { it > 0 }?.coerceIn(30, 300) ?: 0,
                // Każde rozszerzenie ma dać inną propozycję, nawet przy stałym seedzie utworu.
                seed = f.seed.toLongOrNull()?.takeIf { expand == null && it in 0..0xFFFFFFFFL } ?: -1,
                steps = f.steps.toIntOrNull()?.takeIf { it > 0 }?.coerceIn(1, 200) ?: 0,
                sampling = f.sampling,
                audioCodes = if (expand == null) f.audioCodes else emptyList(),
                backend = s.backend,
                composer = s.composer,
                synth = s.synth,
                keepLoaded = keepLoaded,
                expand = expand,
            ),
        )
    }

    private fun freeRam() = Ram.read(getApplication()).let { it.totalBytes - it.usedBytes }

    /** Ciepły proces z tą samą konfiguracją ma już modele w RAM; inny zostanie zabity przed startem. */
    private fun warmSameConfig(s: Settings, keepLoaded: Boolean) =
        client.enginePid != 0 && lastConfig == "${s.backend}/${s.composer}/${s.synth}/$keepLoaded"

    /**
     * Nawet przy wczytywaniu po kolei największy model musi się zmieścić z zapasem na system.
     * Przy krytycznie niskim RAM-ie lepiej odmówić niż dać się zabić LMK w połowie syntezy.
     */
    private fun enoughMemory(s: Settings): Boolean {
        if (warmSameConfig(s, s.keepLoaded) || warmSameConfig(s, !s.keepLoaded)) return true
        val largest = ModelStore.required(s.composer, s.synth).maxOf { it.bytes }
        if (freeRam() >= largest + CRITICAL_MARGIN) return true
        show(
            "Za mało wolnego RAM-u na wybrany model (${largest / 1_000_000_000} GB). " +
                "Zamknij inne aplikacje albo wybierz mniejszy kompozytor/syntezę na karcie Modele.",
        )
        return false
    }

    /** Komplet modeli w RAM-ie nie może wypchnąć z niego systemu, bo telefon przestaje wtedy reagować. */
    private fun fitsInMemory(s: Settings): Boolean {
        if (warmSameConfig(s, true)) return true
        val needed = ModelStore.required(s.composer, s.synth).sumOf { it.bytes } + MEMORY_MARGIN
        if (needed <= freeRam()) return true
        show("Za mało wolnego RAM-u na wszystkie modele naraz. Tym razem wczytam je po kolei.")
        return false
    }

    private fun apply(c: Composition) {
        val base = expandBase
        expandBase = null
        var keptEdits = false
        // Pole zmienione przez użytkownika w trakcie rozszerzania zostaje; wynik LM trafia
        // tylko w pola nietknięte od wysłania zlecenia.
        fun <T> pick(current: T, before: T?, result: T): T =
            if (before == null || current == before) result else { keptEdits = true; current }
        replaceForm { f ->
            val instrumental = c.lyrics.trim().equals(GenerationRequest.INSTRUMENTAL, ignoreCase = true)
            val lyrics = if (instrumental) "" else c.lyrics
            f.copy(
                simple = false,
                instrumental = if (c.target == Expand.SONG) pick(f.instrumental, base?.instrumental, instrumental) else f.instrumental,
                caption = if (c.target == Expand.LYRICS) f.caption else pick(f.caption, base?.caption, c.caption),
                lyrics = if (c.target == Expand.CAPTION) f.lyrics else pick(f.lyrics, base?.lyrics, lyrics.ifBlank { f.lyrics }),
                // Jak w wersji komputerowej: rozszerzenie wypełnia też tempo, tonację, metrum i język.
                bpm = pick(f.bpm, base?.bpm, if (c.bpm > 0) c.bpm.toString() else f.bpm),
                keyscale = pick(f.keyscale, base?.keyscale, Preset.normalizeKey(c.keyscale).ifEmpty { f.keyscale }),
                timesignature = pick(f.timesignature, base?.timesignature, c.timesignature.ifEmpty { f.timesignature }),
                language = pick(
                    f.language, base?.language,
                    c.language.takeIf { !f.instrumental && it.isNotEmpty() && it != "unknown" } ?: f.language,
                ),
                audioCodes = emptyList(),
            )
        }
        if (keptEdits) show("Zostawiłem pola, które zmieniłeś w trakcie rozszerzania. Resztę wypełnił kompozytor.")
    }

    /** Podmienia formularz tak, żeby dało się to cofnąć. */
    private fun replaceForm(change: (Form) -> Form) {
        _undo.value = _form.value
        updateForm(change)
    }

    fun undo() {
        val previous = _undo.value ?: return
        _undo.value = null
        updateForm { previous }
    }

    private fun fill(f: Form, p: Preset) = f.copy(
        simple = false, instrumental = p.instrumental, caption = p.caption, lyrics = p.lyrics, language = p.language,
        duration = if (p.durationSeconds > 0) p.durationSeconds.coerceIn(MIN_DURATION, MAX_DURATION) else f.duration,
        bpm = if (p.bpm > 0) p.bpm.toString() else "", keyscale = p.keyscale, timesignature = p.timesignature,
        seed = if (p.seed >= 0) p.seed.toString() else "",
        // Kroki równe zaleceniom modelu zostawiamy puste, żeby zmiana modelu dobrała własne.
        steps = if (p.steps > 0 && Synth.entries.none { it.steps == p.steps }) p.steps.toString() else "",
        sampling = p.sampling, audioCodes = p.audioCodes,
    )

    fun importJson(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val stream = getApplication<Application>().contentResolver.openInputStream(uri)
                        ?: throw IOException("nie można otworzyć pliku")
                    val bytes = stream.use { it.readNBytes(JSON_LIMIT + 1) }
                    require(bytes.size <= JSON_LIMIT) { "Ten plik jest za duży na ustawienia utworu." }
                    Preset.fromJson(bytes.decodeToString())
                }
            }
            result.fold(
                { p ->
                    replaceForm { f -> fill(f, p) }
                    show(
                        if (p.durationSeconds > MAX_DURATION) "Wczytano. Długość skrócona do limitu telefonu (${MAX_DURATION / 60} min)."
                        else "Wczytano ustawienia utworu.",
                    )
                },
                { show("Nie udało się wczytać: ${it.message}") },
            )
        }
    }

    fun exportForm(uri: Uri) {
        val f = _form.value
        val s = _settings.value
        val preset = Preset(
            caption = f.caption, lyrics = f.lyrics, instrumental = f.instrumental, language = f.language,
            bpm = f.bpm.toIntOrNull() ?: 0, keyscale = f.keyscale, timesignature = f.timesignature,
            durationSeconds = f.duration, seed = f.seed.toLongOrNull() ?: -1, steps = f.steps.toIntOrNull() ?: 0,
            sampling = f.sampling, audioCodes = f.audioCodes,
        )
        writeJson(uri, preset.toJson(s.synth, s.composer))
    }

    fun exportSong(song: Song, uri: Uri) = writeJson(uri, song.toPreset().toJson(song.synth, song.composer))
    fun jsonName(title: String) = songStore.safeName(title) + ".json"

    private fun writeJson(uri: Uri, json: String) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val out = getApplication<Application>().contentResolver.openOutputStream(uri, "wt")
                        ?: throw IOException("nie można otworzyć pliku")
                    out.use { it.write(json.encodeToByteArray()) }
                }
            }
            show(result.fold({ "Zapisano ustawienia JSON." }, { "Zapis nie powiódł się: ${it.message}" }))
        }
    }

    fun cancel() = client.cancel()
    fun dismissEngine() = client.dismiss()

    fun startDownload() = _settings.value.let { DownloadService.start(getApplication(), it.composer, it.synth) }
    fun stopDownload() = DownloadService.stop(getApplication())
    fun deleteModel(spec: ModelStore.Spec) {
        // Proces silnika może trzymać ten model w pamięci; zwolnij go, żeby nie generował ze skasowanego pliku.
        client.release()
        lastConfig = null
        models.delete(spec)
        refreshModels()
    }

    // --- Asystent: model, czat i projekt utworu ---

    fun selectAssistantModel(model: AssistantModel) {
        if (_assistantWork.value != null) {
            return show("Poczekaj, aż asystent skończy bieżącą pracę, albo ją przerwij.")
        }
        _selectedAssistantModel.value = model
        prefs.edit { putString("assistantModel", model.id) }
    }

    /**
     * Pobieranie modelu asystenta tylko na żądanie (postęp w [download], jak modele
     * muzyczne). Bramka SoC jest w UI, jak przy modelach muzycznych: [npuSupported]
     * false znaczy ostrzeżenie i potwierdzenie pobrania mimo to.
     */
    fun startAssistantDownload(model: AssistantModel = _selectedAssistantModel.value) =
        DownloadService.startAssistant(getApplication(), model.spec)

    fun deleteAssistantModel(model: AssistantModel) {
        if (_assistantWork.value != null) {
            return show("Poczekaj, aż asystent skończy bieżącą pracę, albo ją przerwij.")
        }
        // Proces asystenta może trzymać ten model w pamięci; zwolnij go przed kasowaniem pliku.
        if (assistantClient.readyModelId == model.id ||
            (assistant.value as? AssistantState.Loading)?.modelId == model.id ||
            (assistant.value as? AssistantState.Generating)?.modelId == model.id
        ) {
            assistantClient.release()
        }
        models.delete(model.spec)
        refreshModels()
    }

    /**
     * Wczytuje wybrany model asystenta przez arbitra (zwalnia silnik muzyczny,
     * sprawdza RAM). Postęp i wynik: [assistant] Loading -> Ready/Failed.
     */
    fun loadAssistant(model: AssistantModel = _selectedAssistantModel.value) {
        if (_assistantWork.value != null) {
            return show("Poczekaj, aż asystent skończy bieżącą pracę, albo ją przerwij.")
        }
        viewModelScope.launch {
            val result = arbiter.loadAssistant(model)
            if (result is ArbiterResult.Rejected) show(result.message)
        }
    }

    fun cancelAssistant() = assistantClient.cancel()
    fun dismissAssistant() = assistantClient.dismiss()

    /** Zwalnia model asystenta i kończy jego proces; muzyka może potem startować od razu. */
    fun releaseAssistant() {
        if (_assistantWork.value != null) {
            return show("Asystent jeszcze pracuje. Przerwij pracę, zanim zwolnisz model.")
        }
        viewModelScope.launch { assistantClient.shutdownAndAwait() }
    }

    /**
     * Wysyła wiadomość w czacie: dopisuje ją do historii (zapis na dysk od razu,
     * więc przetrwa restart), przycina starsze tury do budżetu kontekstu,
     * w razie potrzeby wczytuje wybrany model przez arbitra i streamuje
     * odpowiedź do [assistantAnswer]. True, gdy wiadomość przyjęto.
     */
    fun sendChat(text: String): Boolean {
        val message = text.trim()
        if (message.isEmpty()) {
            show("Wpisz najpierw wiadomość do asystenta.")
            return false
        }
        if (assistantBusy()) return false
        val system = AssistantPrompt.chatSystem(knowledge())
        val candidate = _chatMessages.value +
            ChatMessage(ChatRole.USER, message, System.currentTimeMillis())
        val trimmed = trimChatForPrompt(candidate, system) ?: return false
        _chatMessages.value = trimmed.messages
        saveChat()
        updateTrimNotice(trimmed.removedTurns)
        startChatGeneration(system, trimmed.messages)
        return true
    }

    /**
     * Generuje odpowiedź jeszcze raz: usuwa ostatnią odpowiedź asystenta
     * (jeśli jest) i pyta model o tę samą ostatnią wiadomość użytkownika.
     * Działa też, gdy poprzednia próba padła przed odpowiedzią.
     */
    fun retryLast() {
        if (assistantBusy()) return
        val messages = _chatMessages.value
        val base = if (messages.lastOrNull()?.role == ChatRole.ASSISTANT) messages.dropLast(1) else messages
        if (base.lastOrNull()?.role != ChatRole.USER) {
            return show("Nie ma jeszcze rozmowy do ponowienia.")
        }
        val system = AssistantPrompt.chatSystem(knowledge())
        val trimmed = trimChatForPrompt(base, system) ?: return
        _chatMessages.value = trimmed.messages
        saveChat()
        updateTrimNotice(trimmed.removedTurns)
        startChatGeneration(system, trimmed.messages)
    }

    /** Czyści historię i projekt oraz zapisuje pustą historię; model zostaje wczytany. */
    fun newChat() {
        if (assistantBusy()) return
        _chatMessages.value = emptyList()
        _assistantProject.value = null
        _chatTrimNotice.value = null
        saveChat()
        runCatching { projectFile.delete() }
    }

    fun dismissTrimNotice() {
        _chatTrimNotice.value = null
    }

    /**
     * Przerywa bieżącą pracę asystenta (czat albo projekt). Częściowa odpowiedź
     * czatu zostaje w historii oznaczona jako przerwana; projekt jest porzucany.
     */
    fun cancelChat() {
        if (_assistantWork.value == null) {
            assistantClient.cancel()
            return
        }
        userCancelled = true
        if (!generationStarted && !orchestrated) {
            // Podpięta po restarcie UI praca jeszcze się wczytuje: nie ma
            // orkiestracji, która by ją domknęła, więc kończymy ją tutaj.
            assistantClient.cancel()
            abortWork(null)
            return
        }
        assistantClient.cancel()
    }

    /**
     * Przygotowuje projekt utworu z rozmowy: historia przycięta do
     * [AssistantPrompt.PROJECT_HISTORY_TOKEN_BUDGET], gramatyka JSON i niska
     * temperatura. Wynik ląduje w [assistantProject] do edycji; surowy JSON
     * nigdy nie trafia do czatu. Przy błędnym wyniku jedna ponowna próba
     * z komunikatem o błędzie w prompcie.
     */
    fun prepareProject(mode: LyricsMode, ownLyrics: String): Boolean {
        if (assistantBusy()) return false
        if (mode == LyricsMode.OWN && ownLyrics.isBlank()) {
            show("Wpisz własny tekst piosenki albo wybierz inny tryb tekstu.")
            return false
        }
        _assistantProject.value = null
        return startProjectAttempt(mode, ownLyrics.trim(), attempt = 0, errorNote = null)
    }

    fun discardProject() {
        _assistantProject.value = null
    }

    /**
     * Zatwierdza (ewentualnie poprawiony w podglądzie) projekt: waliduje,
     * zapisuje historię i projekt, zwalnia LLM i przenosi pola do formularza
     * Twórz przez Preset+fill, z sygnałem przełączenia zakładki. Bez generowania:
     * utwór powstaje dopiero po dotknięciu Generuj na karcie Twórz.
     * Formularz nie ma pola tytułu, więc tytuł zostaje w zapisanym projekcie
     * i w komunikacie.
     */
    fun approveProject(project: AssistantProject) {
        if (_assistantWork.value != null || assistant.value is AssistantState.Generating) {
            return show("Poczekaj, aż asystent skończy bieżącą pracę, albo ją przerwij.")
        }
        val errors = project.validationErrors()
        if (errors.isNotEmpty()) {
            return show("Projekt ma błędy: ${errors.first()}")
        }
        val normalized = project.copy(
            title = project.title.trim(),
            caption = project.caption.trim(),
            lyrics = if (project.instrumental) "" else project.lyrics.trim(),
            vocalLanguage = if (project.instrumental) "" else project.vocalLanguage.trim().lowercase(),
            keyscale = project.keyscale.trim(),
        )
        val preset = Preset(
            caption = normalized.caption,
            lyrics = normalized.lyrics,
            instrumental = normalized.instrumental,
            language = normalized.vocalLanguage,
            bpm = normalized.bpm,
            keyscale = normalized.keyscale,
            timesignature = normalized.timeSignature,
            durationSeconds = normalized.durationSec,
            seed = -1,
            steps = 0,
            // Próbkowanie kompozytora zostaje takie, jak ustawił użytkownik.
            sampling = _form.value.sampling,
            audioCodes = emptyList(),
        )
        // replaceForm zapisuje poprzedni formularz do cofnięcia (Cofnij zmianę pól).
        replaceForm { f -> fill(f, preset) }
        saveChat()
        writeAtomic(projectFile, projectJson(normalized, _assistantProject.value?.mode))
        _assistantProject.value = null
        _openCreateTab.value++
        // LLM zwalnia NPU i RAM przed ewentualnym generowaniem muzyki;
        // arbiter i tak dopilnuje tego przy starcie silnika.
        viewModelScope.launch { assistantClient.shutdownAndAwait() }
        show(
            if (normalized.title.isBlank()) {
                "Projekt przeniesiony na kartę Twórz. Sprawdź pola i dotknij Generuj, gdy będziesz gotowy."
            } else {
                "Projekt „${normalized.title}” przeniesiony na kartę Twórz. " +
                    "Sprawdź pola i dotknij Generuj, gdy będziesz gotowy."
            },
        )
    }

    private fun assistantBusy(): Boolean {
        if (_assistantWork.value != null || assistant.value is AssistantState.Generating) {
            show("Asystent jeszcze pracuje. Poczekaj albo przerwij bieżącą pracę.")
            return true
        }
        return false
    }

    /** Przycina historię do budżetu czatu; null (z komunikatem), gdy ostatnia wiadomość sama nie mieści się w kontekście. */
    private fun trimChatForPrompt(
        candidate: List<ChatMessage>,
        system: String,
    ): AssistantChat.TrimResult? {
        val model = _selectedAssistantModel.value
        val budget = AssistantChat.historyBudget(system, ctxTokens = model.defaultCtx)
        val trimmed = AssistantChat.trim(candidate, budget)
        val estimated = AssistantChat.estimateTokens(system) +
            AssistantChat.estimateTokens(trimmed.messages) + AssistantChat.CHAT_MAX_TOKENS
        if (estimated > model.defaultCtx) {
            show(
                "Ta wiadomość jest za długa na kontekst modelu (${model.defaultCtx} tokenów " +
                    "razem z bazą wiedzy i odpowiedzią). Skróć ją albo zacznij nową rozmowę.",
            )
            return null
        }
        return trimmed
    }

    private fun updateTrimNotice(removedTurns: Int) {
        _chatTrimNotice.value = if (removedTurns > 0) {
            "Starsze tury rozmowy ($removedTurns) usunięto z historii, " +
                "żeby zmieścić się w kontekście modelu."
        } else {
            null
        }
    }

    private fun startChatGeneration(system: String, messages: List<ChatMessage>) {
        val model = _selectedAssistantModel.value
        val request = AssistantGenerateRequest(
            prompt = AssistantPrompt.buildChat(model.chatTemplate, system, messages),
            maxTokens = AssistantChat.CHAT_MAX_TOKENS,
            temperature = model.sampling.temperature,
            topP = model.sampling.topP,
            topK = model.sampling.topK,
        )
        beginWork(AssistantWork.CHAT, request, mode = null, ownLyrics = "", attempt = 0)
    }

    /**
     * Jedna próba przygotowania projektu. [errorNote] z poprzedniej próby trafia
     * do promptu jako dodatkowa wiadomość użytkownika z prośbą o poprawkę.
     * False (z komunikatem), gdy prompt nie mieści się w kontekście.
     */
    private fun startProjectAttempt(
        mode: LyricsMode,
        ownLyrics: String,
        attempt: Int,
        errorNote: String?,
    ): Boolean {
        val model = _selectedAssistantModel.value
        val knowledge = knowledge()
        val correction = errorNote?.let {
            ChatMessage(
                ChatRole.USER,
                "Poprzednia próba przygotowania projektu była błędna: $it " +
                    "Przygotuj projekt jeszcze raz, poprawiając ten błąd " +
                    "i zwracając wyłącznie poprawny obiekt JSON.",
                System.currentTimeMillis(),
            )
        }
        fun promptFor(history: List<ChatMessage>): String = AssistantPrompt.buildProject(
            model.chatTemplate, knowledge,
            if (correction == null) history else history + correction,
            mode, ownLyrics,
        )
        var budget = AssistantPrompt.PROJECT_HISTORY_TOKEN_BUDGET
        var trimmed = AssistantChat.trim(_chatMessages.value, budget)
        var prompt = promptFor(trimmed.messages)
        // Własny tekst i baza wiedzy też zajmują kontekst; historię tniemy mocniej,
        // aż prompt + odpowiedź zmieszczą się w kontekście modelu.
        while (AssistantChat.estimateTokens(prompt) + AssistantProject.MAX_TOKENS > model.defaultCtx &&
            budget > 0
        ) {
            val excess = AssistantChat.estimateTokens(prompt) +
                AssistantProject.MAX_TOKENS - model.defaultCtx
            budget = (budget - excess).coerceAtLeast(0)
            trimmed = AssistantChat.trim(_chatMessages.value, budget)
            prompt = promptFor(trimmed.messages)
        }
        if (AssistantChat.estimateTokens(prompt) + AssistantProject.MAX_TOKENS > model.defaultCtx &&
            trimmed.messages.isNotEmpty()
        ) {
            // Ostatniej wiadomości użytkownika trim nie usuwa; bez historii prompt
            // zwykle mieści się już sam z bazą wiedzy i własnym tekstem.
            prompt = promptFor(emptyList())
            trimmed = AssistantChat.TrimResult(emptyList(), trimmed.removedTurns + 1)
        }
        if (AssistantChat.estimateTokens(prompt) + AssistantProject.MAX_TOKENS > model.defaultCtx) {
            show(
                if (mode == LyricsMode.OWN) {
                    "Własny tekst jest za długi na kontekst modelu razem z bazą wiedzy. Skróć go i spróbuj ponownie."
                } else {
                    "Prompt projektu nie mieści się w kontekście modelu. Zacznij nową rozmowę i spróbuj ponownie."
                },
            )
            return false
        }
        if (attempt == 0 && trimmed.removedTurns > 0) {
            _chatTrimNotice.value =
                "Do projektu użyto tylko ostatnich tur rozmowy (pominięto ${trimmed.removedTurns} starszych), " +
                    "żeby zmieścić się w kontekście modelu. Historia czatu zostaje bez zmian."
        }
        val request = AssistantGenerateRequest(
            prompt = prompt,
            maxTokens = AssistantProject.MAX_TOKENS,
            temperature = PROJECT_TEMPERATURE,
            topP = model.sampling.topP,
            topK = model.sampling.topK,
            grammar = AssistantProjectJson.GRAMMAR,
        )
        beginWork(AssistantWork.PROJECT, request, mode, ownLyrics, attempt)
        return true
    }

    /** Zapisuje niedokończoną pracę na dysk (restart UI) i startuje load+generate. */
    private fun beginWork(
        work: AssistantWork,
        request: AssistantGenerateRequest,
        mode: LyricsMode?,
        ownLyrics: String,
        attempt: Int,
    ) {
        _assistantWork.value = work
        generationStarted = false
        orchestrated = true
        userCancelled = false
        pendingRequest = request
        pendingMode = mode
        pendingOwnLyrics = ownLyrics
        pendingAttempt = attempt
        writePending()
        val model = _selectedAssistantModel.value
        viewModelScope.launch {
            if (!ensureAssistantReady(model)) {
                abortWork(null)
                return@launch
            }
            if (userCancelled) {
                abortWork(null)
                return@launch
            }
            // Flaga przed generate(): kolektor może zobaczyć od razu Ready
            // (StateFlow łączy szybkie przejścia), a finalizacja ma zajść raz.
            generationStarted = true
            if (!assistantClient.generate(request)) {
                generationStarted = false
                abortWork("Asystent nie jest gotowy. Wczytaj model i spróbuj ponownie.")
            }
        }
    }

    /** Wczytuje wybrany model przez arbitra, jeśli trzeba; komunikaty pokazuje sam. */
    private suspend fun ensureAssistantReady(model: AssistantModel): Boolean {
        if (assistantClient.readyModelId == model.id) return true
        if (assistant.value is AssistantState.Loading) {
            // Ręczne wczytywanie w toku: poczekaj na nie, potem doładuj wybrany model.
            val waited = withTimeoutOrNull(ASSISTANT_LOAD_TIMEOUT_MS) {
                assistant.first { it !is AssistantState.Loading }
            }
            if (waited == null) {
                show("Wczytywanie modelu asystenta trwa za długo. Spróbuj ponownie.")
                return false
            }
            if (assistantClient.readyModelId == model.id) return true
            if (userCancelled) return false
        }
        when (val result = arbiter.loadAssistant(model)) {
            is ArbiterResult.Rejected -> {
                show(result.message)
                return false
            }
            ArbiterResult.Ok -> Unit
        }
        if (assistantClient.readyModelId == model.id) return true
        val loaded = withTimeoutOrNull(ASSISTANT_LOAD_TIMEOUT_MS) {
            assistant.first {
                (it is AssistantState.Ready && it.modelId == model.id) ||
                    it is AssistantState.Failed || it is AssistantState.Idle
            }
        }
        return when {
            loaded is AssistantState.Ready -> true
            userCancelled -> false
            loaded is AssistantState.Failed -> {
                show(loaded.message)
                false
            }
            loaded is AssistantState.Idle -> {
                show("Wczytywanie modelu asystenta zostało przerwane.")
                false
            }
            else -> {
                show("Wczytywanie modelu asystenta trwa za długo. Spróbuj ponownie.")
                false
            }
        }
    }

    /**
     * Kolektor stanu procesu asystenta: jedyne miejsce finalizacji generowania,
     * więc odpowiedź dopisuje się do historii dokładnie raz — także gdy UI
     * podepnie się do trwającej pracy po restarcie (attachIfRunning odtwarza
     * strumień odpowiedzi, a wiadomość użytkownika jest już w historii z dysku).
     */
    private fun onAssistantState(state: AssistantState) {
        when (state) {
            is AssistantState.Generating -> generationStarted = true
            is AssistantState.Ready -> when {
                _assistantWork.value != null && generationStarted -> finalizeWork(
                    cancelled = userCancelled || assistantStats.value?.cancelled == true,
                    failed = false,
                )
                // Restart UI w trakcie wczytywania modelu: prompt czeka na dysku,
                // generowanie startuje dopiero teraz, gdy model jest gotowy.
                _assistantWork.value != null && !orchestrated && pendingRequest != null ->
                    resumePendingGenerate()
                else -> Unit
            }
            // Idle po generowaniu: przerwanie z zabiciem procesu albo zwolnienie.
            is AssistantState.Idle ->
                if (_assistantWork.value != null && generationStarted) {
                    finalizeWork(cancelled = true, failed = false)
                }
            is AssistantState.Failed -> when {
                _assistantWork.value != null && generationStarted ->
                    finalizeWork(cancelled = false, failed = true)
                // Podpięta praca padła przy wczytywaniu; orkiestrowaną domyka
                // ensureAssistantReady z własnym komunikatem.
                _assistantWork.value != null && !orchestrated -> abortWork(state.message)
                else -> Unit
            }
            else -> Unit // Loading
        }
    }

    private fun resumePendingGenerate() {
        val request = pendingRequest ?: return
        orchestrated = true
        generationStarted = true
        if (!assistantClient.generate(request)) {
            generationStarted = false
            abortWork("Asystent nie jest gotowy. Wczytaj model i spróbuj ponownie.")
        }
    }

    private fun finalizeWork(cancelled: Boolean, failed: Boolean) {
        val work = _assistantWork.value ?: return
        val answer = assistantAnswer.value
        generationStarted = false
        orchestrated = false
        userCancelled = false
        when (work) {
            // Pending kasujemy przed zapisem historii: śmierć procesu między
            // zapisami gubi odpowiedź, ale nigdy jej nie dubluje.
            AssistantWork.CHAT -> {
                clearWork()
                finishChat(answer, cancelled, failed)
            }
            AssistantWork.PROJECT -> finishProject(answer, cancelled, failed)
        }
    }

    private fun finishChat(answer: String, cancelled: Boolean, failed: Boolean) {
        val text = answer.trim()
        if (text.isEmpty()) {
            show(
                when {
                    cancelled -> "Przerwano. Asystent nie zdążył nic napisać — Ponów spróbuje jeszcze raz."
                    failed -> "Asystent nie zwrócił odpowiedzi."
                    else -> "Asystent zwrócił pustą odpowiedź. Dotknij Ponów, żeby spróbować jeszcze raz."
                },
            )
            return
        }
        val marked = when {
            cancelled -> "$text\n\n(przerwano)"
            failed -> "$text\n\n(przerwano — błąd asystenta)"
            else -> text
        }
        _chatMessages.value = _chatMessages.value +
            ChatMessage(ChatRole.ASSISTANT, marked, System.currentTimeMillis())
        saveChat()
    }

    private fun finishProject(answer: String, cancelled: Boolean, failed: Boolean) {
        if (cancelled || failed) {
            clearWork()
            show(
                if (cancelled) "Przerwano przygotowanie projektu."
                else "Nie udało się przygotować projektu. Szczegóły błędu są na karcie Asystent.",
            )
            return
        }
        val mode = pendingMode ?: LyricsMode.GENERATED_PL
        val ownLyrics = pendingOwnLyrics
        when (val result = parseProject(answer)) {
            is ProjectParseResult.Ok -> {
                if (result.errors.isNotEmpty() && pendingAttempt == 0) {
                    val note = "błędy walidacji: " + result.errors.joinToString(" ")
                    if (startProjectAttempt(mode, ownLyrics, attempt = 1, errorNote = note)) return
                    clearWork()
                    return
                }
                clearWork()
                _assistantProject.value = AssistantProjectState(
                    project = result.project,
                    errors = result.errors,
                    mode = mode,
                    ownLyrics = ownLyrics,
                    revision = ++projectRevision,
                )
                if (result.errors.isNotEmpty()) {
                    show("Projekt ma błędy — popraw je w podglądzie przed zatwierdzeniem.")
                }
            }
            is ProjectParseResult.Failed -> {
                if (pendingAttempt == 0 &&
                    startProjectAttempt(mode, ownLyrics, attempt = 1, errorNote = result.message)
                ) {
                    return
                }
                clearWork()
                show("${result.message} Spróbuj przygotować projekt jeszcze raz.")
            }
        }
    }

    private fun clearWork() {
        _assistantWork.value = null
        pendingRequest = null
        pendingMode = null
        pendingOwnLyrics = ""
        pendingAttempt = 0
        runCatching { pendingFile.delete() }
    }

    private fun abortWork(message: String?) {
        generationStarted = false
        orchestrated = false
        userCancelled = false
        clearWork()
        if (message != null) show(message)
    }

    // --- Pliki asystenta: historia, projekt, niedokończona praca ---

    private fun knowledge(): String = knowledgeCache ?: runCatching {
        getApplication<Application>().assets.open("assistant_knowledge.md")
            .bufferedReader().use { it.readText() }
    }.getOrDefault("").also { knowledgeCache = it }

    private fun loadAssistantChat() {
        _chatMessages.value = AssistantChat.deserialize(
            runCatching { chatFile.readText() }.getOrNull(),
        )
    }

    private fun saveChat() {
        writeAtomic(chatFile, AssistantChat.serialize(_chatMessages.value))
    }

    /** Zapis atomowy tmp+rename; pliki asystenta są małe (historia przycięta do budżetu). */
    private fun writeAtomic(file: File, text: String) {
        runCatching {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }
    }

    private fun writePending() {
        val work = _assistantWork.value ?: return
        val request = pendingRequest ?: return
        val json = JSONObject()
            .put("work", work.name)
            .put("mode", pendingMode?.name ?: "")
            .put("ownLyrics", pendingOwnLyrics)
            .put("attempt", pendingAttempt)
            .put("prompt", request.prompt)
            .put("maxTokens", request.maxTokens)
            .put("temperature", request.temperature.toDouble())
            .put("topP", request.topP.toDouble())
            .put("topK", request.topK)
            .put("grammar", request.grammar)
        writeAtomic(pendingFile, json.toString())
    }

    /** Odtwarza niedokończoną pracę z dysku; true, gdy coś czeka na podpięcie do usługi. */
    private fun restorePendingWork(): Boolean {
        val json = runCatching { JSONObject(pendingFile.readText()) }.getOrNull()
        val work = json?.let { runCatching { AssistantWork.valueOf(it.optString("work")) }.getOrNull() }
        val prompt = json?.optString("prompt").orEmpty()
        if (json == null || work == null || prompt.isBlank()) {
            runCatching { pendingFile.delete() }
            return false
        }
        pendingRequest = AssistantGenerateRequest(
            prompt = prompt,
            maxTokens = json.optInt("maxTokens", 512),
            temperature = json.optDouble("temperature", 0.7).toFloat(),
            topP = json.optDouble("topP", 0.9).toFloat(),
            topK = json.optInt("topK", 0),
            grammar = json.optString("grammar"),
        )
        pendingMode = runCatching { LyricsMode.valueOf(json.optString("mode")) }.getOrNull()
        pendingOwnLyrics = json.optString("ownLyrics")
        pendingAttempt = json.optInt("attempt", 0)
        generationStarted = false
        orchestrated = false
        userCancelled = false
        _assistantWork.value = work
        return true
    }

    private fun projectJson(project: AssistantProject, mode: LyricsMode?): String = JSONObject()
        .put("title", project.title)
        .put("caption", project.caption)
        .put("lyrics", project.lyrics)
        .put("vocalLanguage", project.vocalLanguage)
        .put("bpm", project.bpm)
        .put("keyscale", project.keyscale)
        .put("timeSignature", project.timeSignature)
        .put("durationSec", project.durationSec)
        .put("instrumental", project.instrumental)
        .put("mode", mode?.name ?: "")
        .put("approvedAtMs", System.currentTimeMillis())
        .toString(2)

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
        if (assistant.value is AssistantState.Loading || assistant.value is AssistantState.Generating) {
            return show("Poczekaj, aż asystent skończy pracę.")
        }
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

    /** Te same ustawienia i seed, ale bez zapisanej kompozycji: kompozytor ułoży ją ponownie. */
    fun reuse(song: Song) = replaceForm { f ->
        fill(f, song.toPreset().copy(audioCodes = emptyList())).let { it.copy(language = it.language.ifBlank { f.language }) }
    }

    /** Jeden plik do wysłania, z końcówkami logów kilku ostatnich uruchomień. */
    suspend fun logToShare(): File = withContext(Dispatchers.IO) {
        File(getApplication<Application>().filesDir, "logs/acestep-log.txt").apply {
            parentFile?.mkdirs()
            writeText(
                "AceStepAndroid $version, ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n" +
                    logTail(LOG_SHARE_BYTES),
            )
        }
    }

    suspend fun readLog(): String = withContext(Dispatchers.IO) { logTail(LOG_BYTES) }

    /**
     * Końcówki logów (bieżący i rotowane, od najstarszego), razem co najwyżej [maxBytes].
     * Całych plików nie czytamy: przy verbose długi log mógłby wywrócić UI dokładnie przy awarii.
     */
    private fun logTail(maxBytes: Int): String {
        val dir = File(getApplication<Application>().filesDir, "logs")
        val files = listOf("engine", "assistant").flatMap { base ->
            (3 downTo 0).map { File(dir, if (it == 0) "$base.log" else "$base-$it.log") }
        }.filter { it.isFile }
        if (files.isEmpty()) return ""
        val perFile = (maxBytes / files.size).coerceAtLeast(1)
        return files.joinToString("\n") { file ->
            "===== ${file.name} =====\n" + tailBytes(file, perFile)
        }
    }

    private fun tailBytes(file: File, maxBytes: Int): String = runCatching {
        RandomAccessFile(file, "r").use { raf ->
            val start = (raf.length() - maxBytes).coerceAtLeast(0)
            raf.seek(start)
            val bytes = ByteArray((raf.length() - start).toInt())
            raf.readFully(bytes)
            // Pierwsza linia po cięciu może być urwana w połowie znaku; dekoder zastąpi ją znakiem zastępczym.
            bytes.decodeToString()
        }
    }.getOrDefault("")

    fun show(text: String) { _message.value = text }
    fun messageShown() { _message.value = null }

    override fun onCleared() {
        stopPlayback()
        // Trwające generowanie działa dalej w usłudze na pierwszym planie.
        client.detach()
        assistantClient.detach()
    }

    companion object {
        const val MIN_DURATION = 10
        const val MAX_DURATION = 240
        private const val JSON_LIMIT = 2_000_000
        private const val LOG_BYTES = 60_000
        private const val LOG_SHARE_BYTES = 400_000
        private const val CRITICAL_MARGIN = 1_500_000_000L
        private const val SUPPORTED_SOC = "SM8845"
        private const val ASSISTANT_LOAD_TIMEOUT_MS = 10 * 60_000L
        /** Ile czekamy na podpięcie do usługi asystenta, zanim uznamy odtworzoną pracę za martwą. */
        private const val ATTACH_GRACE_MS = 3_000L
        /** Projekt ma być przewidywalny, nie kreatywny: niska temperatura przy gramatyce JSON. */
        private const val PROJECT_TEMPERATURE = 0.25f
        private const val MEMORY_MARGIN = 2_500_000_000L
    }
}
