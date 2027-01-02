package pl.malcerz.acestep.engine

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

sealed interface EngineState {
    data object Idle : EngineState
    /** [progress] jest null, dopóki proces silnika nie przyjmie zlecenia. */
    data class Running(val progress: JobProgress?, val cancelling: Boolean = false) : EngineState
    data class Done(val songId: String) : EngineState
    data class Composed(val result: Composition) : EngineState
    data class Failed(val message: String) : EngineState
}

/** Strona UI połączenia z [EngineService]. Używać z wątku głównego. */
class EngineClient(private val context: Context) {
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    val state: StateFlow<EngineState> = _state

    /**
     * Proces silnika. Silnik może w nim utknąć na dobre, dlatego UI musi umieć go zabić.
     * [generation] to numer wiązania, pod którym proces odpowiada (patrz [Msg.TOKEN]); po
     * odpięciu podmieniamy go na nowy, żeby spóźnione odpowiedzi przestały pasować.
     */
    private class EngineProcess(var generation: Long) {
        var pid = 0
        @Volatile
        var alive = true
    }

    private val main = Handler(Looper.getMainLooper())
    private var service: Messenger? = null
    private var connection: ServiceConnection? = null
    private var process: EngineProcess? = null

    /** Zlecenie wysłane dopiero po połączeniu; null, gdy usługa już je przyjęła. */
    private var pending: GenerationRequest? = null
    private var keepLoaded = false

    /** Konfiguracja modeli w działającym procesie. */
    private var loaded: String? = null

    val enginePid get() = process?.takeIf { it.alive }?.pid ?: 0

    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
        val current = process
        val pid = msg.data.getInt(Msg.PID)
        // Spóźnione wiadomości z poprzedniego wiązania nie mogą zmienić stanu nowego zlecenia
        // ani nadpisać PID nowego procesu; rozstrzyga numer wiązania, nie sam PID.
        if (current != null && msg.data.getLong(Msg.TOKEN) == current.generation) {
            if (msg.what == Msg.HELLO) {
                // PID ustala pierwsze HELLO tego wiązania; inne w tym samym wiązaniu jest spóźnione.
                if (current.pid == 0 && pid > 0) current.pid = pid
            } else if (pid == current.pid) {
                when (msg.what) {
                    Msg.PROGRESS -> {
                        pending = null
                        _state.value = EngineState.Running(
                            jobProgressFrom(msg.data), (_state.value as? EngineState.Running)?.cancelling == true,
                        )
                    }
                    Msg.DONE -> finish(EngineState.Done(msg.data.getString("id").orEmpty()))
                    Msg.COMPOSED -> finish(EngineState.Composed(Composition.from(msg.data)))
                    Msg.CANCELLED -> finish(EngineState.Idle, processGone = msg.data.getBoolean(Msg.KILLED))
                    Msg.FAILED -> finish(EngineState.Failed(msg.data.getString("error").orEmpty()), processGone = true)
                }
            }
        }
        true
    })

    /** Podpina się do generowania, które trwa od poprzedniego uruchomienia UI. Niczego nie startuje. */
    fun attachIfRunning() {
        if (service == null) bind(0)
    }

    fun generate(request: GenerationRequest) {
        if (_state.value is EngineState.Running) return
        _state.value = EngineState.Running(null)
        keepLoaded = request.keepLoaded
        pending = request
        if (service != null && loaded == request.config) deliver() else startFresh(request)
    }

    /**
     * Inne modele zawsze dostają nowy proces. Poprzedni musi najpierw zniknąć, bo jego sesja
     * zajmuje pamięć NPU i kilka GB RAM-u.
     */
    private fun startFresh(request: GenerationRequest) {
        val old = process
        unbind()
        var nextKillAt = OLD_PROCESS_KILL_MS
        fun await(waitedMs: Long) {
            if (pending !== request) return
            when {
                old == null || !old.alive -> {
                    // Jądro zwalnia bufory NPU chwilę po śmierci procesu.
                    main.postDelayed(
                        { if (pending === request) bind(Context.BIND_AUTO_CREATE) },
                        if (old != null) SETTLE_MS else 0,
                    )
                }
                // Nigdy nie bindujemy do żywego starego procesu: przyjąłby zlecenie na starych
                // modelach. Zamiast tego powtarzamy kill, a po limicie zgłaszamy błąd; limit
                // osiąga praktycznie tylko proces o nieznanym PID, którego nie da się zabić.
                waitedMs >= OLD_PROCESS_LIMIT_MS -> finish(
                    EngineState.Failed(
                        "Poprzedni proces silnika nie zakończył się, więc nie startuję nowego na starych modelach. " +
                            "Spróbuj ponownie za chwilę.",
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

    /** Przerywa zawsze: najpierw grzecznie, a gdy silnik nie reaguje, zabijając jego proces. */
    fun cancel() {
        val running = _state.value as? EngineState.Running ?: return
        if (pending != null && service == null) {
            // Zlecenie jeszcze nie ruszyło: czekamy w startFresh na śmierć starego procesu albo
            // na połączenie. Samo porzucenie zlecenia zostawiłoby ciepły proces z modelami w RAM,
            // więc zabijamy go od razu; oczekiwanie w startFresh samo się skończy, bo pending znika.
            process?.let(::kill)
            return finish(EngineState.Idle, processGone = true)
        }
        if (running.cancelling) return
        _state.value = running.copy(cancelling = true)
        send(Msg.CANCEL)
        // Usługa sama kończy swój proces wcześniej; to zabezpieczenie na wypadek, gdyby i ona utknęła.
        main.postDelayed(forceCancel, FORCE_CANCEL_MS)
    }

    private val forceCancel = Runnable {
        if ((_state.value as? EngineState.Running)?.cancelling == true) {
            process?.let(::kill)
            finish(EngineState.Idle, processGone = true)
        }
    }

    private fun kill(p: EngineProcess) {
        if (p.alive && p.pid > 0) Process.killProcess(p.pid)
    }

    fun dismiss() {
        if (_state.value !is EngineState.Running) _state.value = EngineState.Idle
    }

    /** Zwalnia modele trzymane w pamięci. */
    fun release() {
        if (_state.value !is EngineState.Running) unbind()
    }

    /**
     * Zwalnia silnik i czeka na śmierć jego procesu (arbiter silników: jeden silnik
     * naraz, więc przed load asystenta sesje NPU i RAM muszą być już wolne). Zabija
     * od razu, także w trakcie generowania — trwający utwór przepada. True, gdy
     * proces faktycznie zniknął.
     */
    suspend fun shutdownAndAwait(timeoutMs: Long = OLD_PROCESS_LIMIT_MS): Boolean {
        val old = process
        pending = null
        keepLoaded = false
        main.removeCallbacks(forceCancel)
        unbind()
        if (_state.value is EngineState.Running) _state.value = EngineState.Idle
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

    /**
     * UI znika; rozpoczęte generowanie trwa dalej w usłudze, a gotowa piosenka i tak ląduje na
     * dysku. Stan Running nie może zostać na zawsze, więc wraca do Idle razem z porzuconym
     * zleceniem i odliczaniem przymusowego przerwania; po powrocie attachIfRunning odtworzy
     * Running z postępu, jeśli generowanie jeszcze trwa. Oczekiwanie w startFresh kończy się
     * samo, bo pending znika, a spóźnione odpowiedzi odrzuca unbind().
     */
    fun detach() {
        pending = null
        keepLoaded = false
        main.removeCallbacks(forceCancel)
        if (_state.value is EngineState.Running) _state.value = EngineState.Idle
        unbind()
    }

    private fun bind(flags: Int) {
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) {
                    // Połączenie porzucone przed zestawieniem (cancel, detach): zwalniamy je,
                    // żeby świeżo utworzony proces usługi nie został bez potrzeby.
                    runCatching { context.unbindService(this) }
                    return
                }
                // Każde zestawienie połączenia to nowe wiązanie, także ponowne po śmierci procesu.
                val p = EngineProcess(nextGeneration())
                process = p
                loaded = null
                try {
                    binder.linkToDeath({ p.alive = false }, 0)
                } catch (_: RemoteException) {
                    p.alive = false
                }
                service = Messenger(binder)
                send(Msg.REGISTER)
                deliver()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                service = null
                loaded = null
                val running = _state.value as? EngineState.Running
                when {
                    // Proces zginął, zanim przyjął zlecenie; system połączy nas ponownie.
                    pending != null && running?.cancelling != true -> Unit
                    running == null -> unbind()
                    running.cancelling -> finish(EngineState.Idle, processGone = true)
                    else -> finish(EngineState.Failed(crashReason()), processGone = true)
                }
            }
        }
        connection = c
        if (!context.bindService(Intent(context, EngineService::class.java), c, flags) && flags != 0) {
            finish(EngineState.Failed("Nie udało się uruchomić usługi silnika."), processGone = true)
        }
    }

    private fun deliver() {
        val request = pending ?: return
        try {
            ContextCompat.startForegroundService(context, Intent(context, EngineService::class.java))
        } catch (e: IllegalStateException) {
            finish(EngineState.Failed("System nie pozwolił uruchomić generowania w tle. Otwórz aplikację i spróbuj ponownie."))
            return
        }
        loaded = request.config
        send(Msg.START, request)
    }

    private fun send(what: Int, request: GenerationRequest? = null) {
        try {
            service?.send(Message.obtain(null, what).apply {
                replyTo = replies
                data = (request?.toBundle() ?: Bundle()).apply {
                    putLong(Msg.TOKEN, process?.generation ?: 0L)
                }
            })
        } catch (_: RemoteException) {
            service = null
        }
    }

    private fun finish(state: EngineState, processGone: Boolean = false) {
        pending = null
        main.removeCallbacks(forceCancel)
        if (!keepLoaded || processGone) unbind()
        _state.value = state
    }

    /**
     * [process] zostaje, bo następne zlecenie musi poczekać na jego koniec, ale numer wiązania
     * podmieniamy: odpowiedzi spóźnione po odpięciu nie pasują już do żadnego bieżącego wiązania.
     */
    private fun unbind() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        service = null
        loaded = null
        process?.generation = nextGeneration()
    }

    /** Wołane na wątku głównym, więc czyta tylko ogon logu, nie cały plik; komunikat jak dotąd. */
    private fun crashReason(): String {
        val tail = runCatching {
            RandomAccessFile(EngineService.logFile(context), "r").use { file ->
                val length = file.length()
                val start = maxOf(0L, length - LOG_TAIL_BYTES)
                file.seek(start)
                val bytes = ByteArray((length - start).toInt())
                file.readFully(bytes)
                // Początek ogona może przeciąć znak UTF-8; znaczniki poniżej są ASCII, więc to bez znaczenia.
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
        private const val SETTLE_MS = 400L
        private const val FORCE_CANCEL_MS = 5000L
        private const val LOG_TAIL_BYTES = 64L * 1024

        /** Wspólny licznik wiązań; spóźniona wiadomość do poprzedniego klienta też ma inny numer. */
        private val generations = AtomicLong()
        private fun nextGeneration() = generations.incrementAndGet()

        const val CRASH = "Proces silnika został przerwany. Szczegóły są w logu (karta Modele)."
        const val NPU_STALL = "NPU przestało odpowiadać i silnik został zatrzymany. Spróbuj ponownie. " +
            "Jeśli to się powtarza, wyślij log z karty Modele."
    }
}
