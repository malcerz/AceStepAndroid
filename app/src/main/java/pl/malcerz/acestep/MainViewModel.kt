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
import pl.malcerz.acestep.assistant.AssistantBackendInfo
import pl.malcerz.acestep.assistant.AssistantClient
import pl.malcerz.acestep.assistant.AssistantGenerateRequest
import pl.malcerz.acestep.assistant.AssistantModel
import pl.malcerz.acestep.assistant.AssistantModels
import pl.malcerz.acestep.assistant.AssistantPrompt
import pl.malcerz.acestep.assistant.AssistantState
import pl.malcerz.acestep.assistant.AssistantStats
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

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val songStore = SongStore(app)
    private val models = ModelStore(app)
    private val client = EngineClient(app)
    private val assistantClient = AssistantClient(app)

    /** Jeden silnik naraz: arbiter zwalnia drugi przed startem każdego z nich. */
    private val arbiter = EngineArbiter(app, client, assistantClient, models)

    val engine: StateFlow<EngineState> = client.state

    // Asystent (spike): stan, streamowana odpowiedź, statystyki i backend dla UI.
    val assistant: StateFlow<AssistantState> = assistantClient.state
    val assistantAnswer: StateFlow<String> = assistantClient.answer
    val assistantStats: StateFlow<AssistantStats?> = assistantClient.stats
    val assistantBackendInfo: StateFlow<AssistantBackendInfo?> = assistantClient.backendInfo
    val assistantModels: List<AssistantModel> = AssistantModels.ALL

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
        client.attachIfRunning()
        assistantClient.attachIfRunning()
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

    // --- Asystent (spike) ---

    fun selectAssistantModel(model: AssistantModel) {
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
        viewModelScope.launch {
            val result = arbiter.loadAssistant(model)
            if (result is ArbiterResult.Rejected) show(result.message)
        }
    }

    /**
     * Prompt testowy spike'a: w razie potrzeby najpierw wczytuje wybrany model
     * (przez arbitra), potem zadaje pytanie. Odpowiedź streamuje do [assistantAnswer],
     * statystyki po końcu lądują w [assistantStats].
     */
    fun askAssistant(question: String, maxTokens: Int = 512) {
        if (question.isBlank()) return show("Wpisz najpierw pytanie do asystenta.")
        if (assistant.value is AssistantState.Generating) {
            return show("Asystent jeszcze pisze poprzednią odpowiedź.")
        }
        val model = _selectedAssistantModel.value
        viewModelScope.launch {
            if (assistantClient.readyModelId != model.id) {
                when (val result = arbiter.loadAssistant(model)) {
                    is ArbiterResult.Rejected -> {
                        show(result.message)
                        return@launch
                    }
                    ArbiterResult.Ok -> Unit
                }
                val loaded = withTimeoutOrNull(ASSISTANT_LOAD_TIMEOUT_MS) {
                    assistant.first {
                        (it is AssistantState.Ready && it.modelId == model.id) ||
                            it is AssistantState.Failed
                    }
                }
                if (loaded !is AssistantState.Ready) {
                    show(
                        (loaded as? AssistantState.Failed)?.message
                            ?: "Wczytywanie modelu asystenta trwa za długo. Spróbuj ponownie.",
                    )
                    return@launch
                }
            }
            val accepted = assistantClient.generate(
                AssistantGenerateRequest(
                    prompt = AssistantPrompt.spike(model, question),
                    maxTokens = maxTokens,
                    temperature = model.sampling.temperature,
                    topP = model.sampling.topP,
                    topK = model.sampling.topK,
                ),
            )
            if (!accepted) show("Asystent nie jest gotowy. Wczytaj model i spróbuj ponownie.")
        }
    }

    fun cancelAssistant() = assistantClient.cancel()
    fun dismissAssistant() = assistantClient.dismiss()

    /** Zwalnia model asystenta i kończy jego proces; muzyka może potem startować od razu. */
    fun releaseAssistant() {
        viewModelScope.launch { assistantClient.shutdownAndAwait() }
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
        private const val MEMORY_MARGIN = 2_500_000_000L
    }
}
