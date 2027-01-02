package pl.malcerz.acestep.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

sealed interface AssistantState {
    data object Idle : AssistantState
    data class Loading(val modelId: String) : AssistantState
    /** Model wczytany w procesie ":assistant", gotowy na pytanie. */
    data class Ready(val modelId: String) : AssistantState
    /** Odpowiedź rośnie w [AssistantClient.answer]. */
    data class Generating(val modelId: String, val cancelling: Boolean = false) : AssistantState
    data class Failed(val message: String) : AssistantState
}

/**
 * Strona UI połączenia z [AssistantService]. Używać z wątku głównego.
 * Jeden model naraz: zmiana modelu albo urządzeń zabija poprzedni proces i czeka
 * na jego śmierć, bo sesje NPU i RAM zwalnia dopiero koniec procesu.
 */
class AssistantClient(private val context: Context) {
    private val _state = MutableStateFlow<AssistantState>(AssistantState.Idle)
    val state: StateFlow<AssistantState> = _state

    /** Bieżąca albo ostatnia odpowiedź; rośnie tokenami w trakcie [AssistantState.Generating]. */
    private val _answer = MutableStateFlow("")
    val answer: StateFlow<String> = _answer

    /** Statystyki ostatniego load/generate, także po anulowaniu. */
    private val _stats = MutableStateFlow<AssistantStats?>(null)
    val stats: StateFlow<AssistantStats?> = _stats

    /** Co faktycznie wczytano (urządzenia, warstwy, kontekst); null, gdy nic nie siedzi w RAM. */
    private val _backendInfo = MutableStateFlow<AssistantBackendInfo?>(null)
    val backendInfo: StateFlow<AssistantBackendInfo?> = _backendInfo

    private class AssistantProcess(var generation: Long) {
        var pid = 0
        @Volatile
        var alive = true
    }

    private val main = Handler(Looper.getMainLooper())
    private val decoder = Utf8StreamDecoder()
    private var service: Messenger? = null
    private var connection: ServiceConnection? = null
    private var process: AssistantProcess? = null

    /** Load wysłany dopiero po połączeniu; null, gdy usługa już go przyjęła. */
    private var pendingLoad: AssistantLoadRequest? = null

    /** Konfiguracja modelu w działającym procesie; null, gdy nic nie jest wczytane. */
    private var loadedConfig: String? = null
    private var loadedModelId: String? = null

    val assistantPid get() = process?.takeIf { it.alive }?.pid ?: 0

    /** Model gotowy na pytanie, albo null. */
    val readyModelId: String? get() = (_state.value as? AssistantState.Ready)?.modelId

    /** Konfiguracja wczytanego modelu (AssistantLoadRequest.config), albo null. */
    val currentConfig: String? get() = loadedConfig

    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val current = process
        val pid = msg.data.getInt(AssistantMsg.PID)
        // Spóźnione wiadomości z poprzedniego wiązania nie mogą zmienić stanu nowego
        // zlecenia ani nadpisać PID nowego procesu; rozstrzyga numer wiązania.
        if (current != null && msg.data.getLong(AssistantMsg.BINDING) == current.generation) {
            if (msg.what == AssistantMsg.HELLO) {
                if (current.pid == 0 && pid > 0) current.pid = pid
            } else if (pid == current.pid) {
                when (msg.what) {
                    AssistantMsg.LOADING -> {
                        val modelId = msg.data.getString(AssistantMsg.MODEL_ID).orEmpty()
                        if (_state.value !is AssistantState.Generating) {
                            _state.value = AssistantState.Loading(modelId)
                        }
                    }
                    AssistantMsg.LOADED -> onLoaded(msg.data)
                    AssistantMsg.TOKEN -> onToken(msg.data)
                    AssistantMsg.DONE -> {
                        _answer.value = msg.data.getString(AssistantMsg.TEXT).orEmpty()
                        updateStats(msg.data)
                        finish(AssistantState.Ready(loadedModelId.orEmpty()))
                    }
                    AssistantMsg.CANCELLED -> {
                        updateStats(msg.data)
                        if (msg.data.getBoolean(AssistantMsg.KILLED)) {
                            finish(AssistantState.Idle, processGone = true)
                        } else {
                            finish(AssistantState.Ready(loadedModelId.orEmpty()))
                        }
                    }
                    AssistantMsg.FAILED -> finish(
                        AssistantState.Failed(msg.data.getString(AssistantMsg.ERROR).orEmpty()),
                        processGone = msg.data.getBoolean(AssistantMsg.KILLED),
                    )
                    AssistantMsg.RELEASED -> finish(AssistantState.Idle, processGone = true)
                    AssistantMsg.STATS_RESULT -> updateStats(msg.data)
                }
            }
        }
        true
    })

    private fun onLoaded(data: Bundle) {
        val modelId = data.getString(AssistantMsg.MODEL_ID).orEmpty()
        val info = parseAssistantBackendInfo(data.getString(AssistantMsg.BACKEND_INFO).orEmpty())
        _backendInfo.value = info
        updateStats(data)
        loadedModelId = modelId
        // Przy podpięciu do ciepłego procesu nie znamy liczby wątków; konfiguracja
        // z backendInfo może się różnić od żądanej i następny load wystartuje świeży
        // proces. To bezpieczniejsze niż ciche użycie innego kontekstu niż wybrany.
        loadedConfig = pendingLoad?.config
            ?: "$modelId/${info.devices}/${info.ctx}/${AssistantLoadRequest.DEFAULT_THREADS}"
        pendingLoad = null
        _state.value = if (data.getBoolean(AssistantMsg.GENERATING)) {
            AssistantState.Generating(modelId)
        } else {
            AssistantState.Ready(modelId)
        }
    }

    private fun onToken(data: Bundle) {
        val piece = data.getByteArray(AssistantMsg.PIECE) ?: return
        if (data.getBoolean(AssistantMsg.REPLACE)) {
            decoder.reset()
            _answer.value = ""
        }
        _answer.value += decoder.decode(piece)
    }

    private fun updateStats(data: Bundle) {
        val raw = data.getString(AssistantMsg.STATS_TEXT)
        if (!raw.isNullOrBlank()) _stats.value = parseAssistantStats(raw)
    }

    /** Podpina się do asystenta z poprzedniego uruchomienia UI. Niczego nie startuje. */
    fun attachIfRunning() {
        if (service == null) bind(0)
    }

    /**
     * Wczytuje model; true, gdy przyjęto (albo ten sam model już jest gotowy).
     * W trakcie Loading/Generating zwraca false i nic nie robi.
     */
    fun load(request: AssistantLoadRequest): Boolean {
        when (_state.value) {
            is AssistantState.Loading, is AssistantState.Generating -> return false
            is AssistantState.Ready -> if (loadedConfig == request.config) return true
            else -> Unit
        }
        _state.value = AssistantState.Loading(request.modelId)
        pendingLoad = request
        if (service != null && loadedConfig == request.config) deliverLoad() else startFresh(request)
        return true
    }

    /** Inny model zawsze dostaje nowy proces; poprzedni musi najpierw zniknąć. */
    private fun startFresh(request: AssistantLoadRequest) {
        val old = process
        unbind()
        var nextKillAt = OLD_PROCESS_KILL_MS
        fun await(waitedMs: Long) {
            if (pendingLoad !== request) return
            when {
                old == null || !old.alive -> {
                    // Jądro zwalnia bufory NPU chwilę po śmierci procesu.
                    main.postDelayed(
                        { if (pendingLoad === request) bind(Context.BIND_AUTO_CREATE) },
                        if (old != null) SETTLE_MS else 0,
                    )
                }
                waitedMs >= OLD_PROCESS_LIMIT_MS -> finish(
                    AssistantState.Failed(
                        "Poprzedni proces asystenta nie zakończył się, więc nie startuję nowego " +
                            "na starym modelu. Spróbuj ponownie za chwilę.",
                    ),
                    processGone = true,
                )
                else -> {
                    if (old.pid > 0 && waitedMs >= nextKillAt) {
                        kill(old)
                        nextKillAt = waitedMs + OLD_PROCESS_KILL_RETRY_MS
                    }
                    main.postDelayed({ await(waitedMs + POLL_MS) }, POLL_MS)
                }
            }
        }
        await(0)
    }

    /**
     * Zadaje pytanie wczytanemu modelowi; true, gdy przyjęto. Odpowiedź streamuje
     * do [answer], statystyki po końcu (też po anulowaniu) lądują w [stats].
     */
    fun generate(request: AssistantGenerateRequest): Boolean {
        val ready = _state.value as? AssistantState.Ready ?: return false
        decoder.reset()
        _answer.value = ""
        _state.value = AssistantState.Generating(ready.modelId)
        try {
            ContextCompat.startForegroundService(context, Intent(context, AssistantService::class.java))
        } catch (_: IllegalStateException) {
            _state.value = AssistantState.Failed(
                "System nie pozwolił uruchomić asystenta w tle. Otwórz aplikację i spróbuj ponownie.",
            )
            return false
        }
        send(AssistantMsg.GENERATE, request.toBundle())
        return true
    }

    /**
     * Przerywa zawsze. W trakcie generowania najpierw grzecznie (model zostaje w RAM),
     * a gdy asystent nie reaguje, zabijając jego proces (model trzeba wczytać od nowa).
     * W trakcie load nie ma grzecznego przerwania, więc proces ginie od razu.
     */
    fun cancel() {
        when (val state = _state.value) {
            is AssistantState.Loading -> {
                pendingLoad = null
                process?.let(::kill)
                finish(AssistantState.Idle, processGone = true)
            }
            is AssistantState.Generating -> {
                if (state.cancelling) return
                _state.value = state.copy(cancelling = true)
                send(AssistantMsg.CANCEL)
                // Usługa sama kończy swój proces wcześniej; to zabezpieczenie, gdyby i ona utknęła.
                main.postDelayed(forceCancel, FORCE_CANCEL_MS)
            }
            else -> Unit
        }
    }

    private val forceCancel = Runnable {
        if ((_state.value as? AssistantState.Generating)?.cancelling == true) {
            process?.let(::kill)
            finish(AssistantState.Idle, processGone = true)
        }
    }

    private fun kill(p: AssistantProcess) {
        if (p.alive && p.pid > 0) Process.killProcess(p.pid)
    }

    /** Prosi o świeże statystyki; wynik ląduje w [stats]. W trakcie pracy poczeka na jej koniec. */
    fun requestStats() {
        if (service != null && loadedModelId != null) send(AssistantMsg.STATS)
    }

    /** Zwalnia model i kończy proces asystenta, bez czekania na potwierdzenie. */
    fun release() {
        if (service != null) send(AssistantMsg.RELEASE)
        pendingLoad = null
        main.removeCallbacks(forceCancel)
        unbind()
        loadedConfig = null
        loadedModelId = null
        _backendInfo.value = null
        _state.value = AssistantState.Idle
    }

    /**
     * Zwalnia asystenta i czeka na śmierć jego procesu (arbiter silników: jeden silnik
     * naraz, więc przed generowaniem muzyki sesje NPU i RAM muszą być już wolne).
     * Zabija od razu, także w trakcie generowania; true, gdy proces faktycznie zniknął.
     */
    suspend fun shutdownAndAwait(timeoutMs: Long = SHUTDOWN_LIMIT_MS): Boolean {
        val old = process
        pendingLoad = null
        main.removeCallbacks(forceCancel)
        if (service != null) send(AssistantMsg.RELEASE)
        unbind()
        loadedConfig = null
        loadedModelId = null
        _backendInfo.value = null
        _state.value = AssistantState.Idle
        if (old == null) return true
        kill(old)
        var waitedMs = 0L
        while (old.alive && waitedMs < timeoutMs) {
            delay(POLL_MS)
            waitedMs += POLL_MS
            // PID mógł dojść dopiero w HELLO po pierwszym kill.
            if (old.alive && waitedMs % OLD_PROCESS_KILL_RETRY_MS == 0L) kill(old)
        }
        return !old.alive
    }

    fun dismiss() {
        if (_state.value is AssistantState.Failed) {
            val modelId = loadedModelId
            _state.value = if (modelId != null && service != null) {
                AssistantState.Ready(modelId)
            } else {
                AssistantState.Idle
            }
        }
    }

    /**
     * UI znika; trwające generowanie działa dalej w usłudze na pierwszym planie,
     * a po powrocie [attachIfRunning] odtwarza stan z odpowiedzią. Ciepły model bez
     * pracy ginie razem z odpięciem usługi powiązanej, więc stan wraca do Idle.
     */
    fun detach() {
        pendingLoad = null
        main.removeCallbacks(forceCancel)
        unbind()
        loadedConfig = null
        loadedModelId = null
        _backendInfo.value = null
        _state.value = AssistantState.Idle
    }

    private fun bind(flags: Int) {
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) {
                    runCatching { context.unbindService(this) }
                    return
                }
                val p = AssistantProcess(nextGeneration())
                process = p
                try {
                    binder.linkToDeath({ p.alive = false }, 0)
                } catch (_: RemoteException) {
                    p.alive = false
                }
                service = Messenger(binder)
                send(AssistantMsg.REGISTER)
                deliverLoad()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                service = null
                val state = _state.value
                when {
                    // Proces zginął, zanim przyjął load; system połączy nas ponownie.
                    pendingLoad != null && state is AssistantState.Loading -> Unit
                    state is AssistantState.Generating && state.cancelling ->
                        finish(AssistantState.Idle, processGone = true)
                    state is AssistantState.Loading || state is AssistantState.Generating ->
                        finish(AssistantState.Failed(crashReason()), processGone = true)
                    // Ciepły model zginął razem z procesem (np. LMK).
                    state is AssistantState.Ready -> finish(AssistantState.Idle, processGone = true)
                    else -> unbind()
                }
            }
        }
        connection = c
        if (!context.bindService(Intent(context, AssistantService::class.java), c, flags) && flags != 0) {
            finish(AssistantState.Failed("Nie udało się uruchomić usługi asystenta."), processGone = true)
        }
    }

    private fun deliverLoad() {
        val request = pendingLoad ?: return
        try {
            ContextCompat.startForegroundService(context, Intent(context, AssistantService::class.java))
        } catch (_: IllegalStateException) {
            finish(
                AssistantState.Failed(
                    "System nie pozwolił uruchomić asystenta w tle. Otwórz aplikację i spróbuj ponownie.",
                ),
                processGone = true,
            )
            return
        }
        loadedConfig = request.config
        send(AssistantMsg.LOAD, request.toBundle())
    }

    private fun send(what: Int, data: Bundle = Bundle()) {
        try {
            service?.send(Message.obtain(null, what).apply {
                replyTo = replies
                this.data = data.apply { putLong(AssistantMsg.BINDING, process?.generation ?: 0L) }
            })
        } catch (_: RemoteException) {
            service = null
        }
    }

    private fun finish(state: AssistantState, processGone: Boolean = false) {
        pendingLoad = null
        main.removeCallbacks(forceCancel)
        if (processGone) {
            unbind()
            loadedConfig = null
            loadedModelId = null
            _backendInfo.value = null
        }
        _state.value = state
    }

    /**
     * [process] zostaje, bo następny load musi poczekać na jego koniec, ale numer
     * wiązania podmieniamy: spóźnione odpowiedzi nie pasują już do żadnego wiązania.
     */
    private fun unbind() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        service = null
        process?.generation = nextGeneration()
    }

    /** Wołane na wątku głównym, więc czyta tylko ogon logu, nie cały plik. */
    private fun crashReason(): String {
        val tail = runCatching {
            RandomAccessFile(AssistantService.logFile(context), "r").use { file ->
                val length = file.length()
                val start = maxOf(0L, length - LOG_TAIL_BYTES)
                file.seek(start)
                val bytes = ByteArray((length - start).toInt())
                file.readFully(bytes)
                String(bytes, Charsets.UTF_8).takeLast(4000)
            }
        }.getOrDefault("")
        return if ("stopped responding" in tail || "ggml-hex: dspqueue" in tail) NPU_STALL else CRASH
    }

    companion object {
        private const val POLL_MS = 50L
        private const val OLD_PROCESS_KILL_MS = 500L
        private const val OLD_PROCESS_KILL_RETRY_MS = 1000L
        private const val OLD_PROCESS_LIMIT_MS = 15_000L
        private const val SHUTDOWN_LIMIT_MS = 15_000L
        private const val SETTLE_MS = 400L
        private const val FORCE_CANCEL_MS = 5000L
        private const val LOG_TAIL_BYTES = 64L * 1024

        private val generations = AtomicLong()
        private fun nextGeneration() = generations.incrementAndGet()

        const val CRASH = "Proces asystenta został przerwany. Szczegóły są w logu asystenta."
        const val NPU_STALL = "NPU przestało odpowiadać i asystent został zatrzymany. Spróbuj ponownie. " +
            "Jeśli to się powtarza, wyślij log asystenta."
    }
}
