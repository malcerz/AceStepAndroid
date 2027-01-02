package pl.malcerz.acestep.engine

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.RemoteException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

    /** Proces silnika. Silnik może w nim utknąć na dobre, dlatego UI musi umieć go zabić. */
    private class EngineProcess {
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
        val pid = msg.data.getInt(Msg.PID)
        if (msg.what == Msg.HELLO) process?.pid = pid
        // Spóźnione wiadomości od procesu, którego już nie używamy, nie mogą zmienić stanu nowego zlecenia.
        if (pid == process?.pid) {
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
        true
    })

    /** Podpina się do generowania, które trwa od poprzedniego uruchomienia UI. Niczego nie startuje. */
    fun attachIfRunning() = bind(0)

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
        fun await(waitedMs: Long) {
            if (pending !== request) return
            if (old?.alive == true && waitedMs < OLD_PROCESS_LIMIT_MS) {
                if (waitedMs == OLD_PROCESS_KILL_MS) kill(old)
                main.postDelayed({ await(waitedMs + POLL_MS) }, POLL_MS)
            } else {
                // Jądro zwalnia bufory NPU chwilę po śmierci procesu.
                main.postDelayed({ if (pending === request) bind(Context.BIND_AUTO_CREATE) }, if (old != null) SETTLE_MS else 0)
            }
        }
        await(0)
    }

    /** Przerywa zawsze: najpierw grzecznie, a gdy silnik nie reaguje, zabijając jego proces. */
    fun cancel() {
        val running = _state.value as? EngineState.Running ?: return
        if (pending != null && service == null) return finish(EngineState.Idle, processGone = true)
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

    /** UI znika; rozpoczęte generowanie trwa dalej w usłudze. */
    fun detach() {
        main.removeCallbacksAndMessages(null)
        unbind()
    }

    private fun bind(flags: Int) {
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                val p = EngineProcess()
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
                request?.let { data = it.toBundle() }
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

    /** [process] zostaje, bo następne zlecenie musi poczekać na jego koniec. */
    private fun unbind() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        service = null
        loaded = null
    }

    private fun crashReason(): String {
        val tail = runCatching { EngineService.logFile(context).readText().takeLast(4000) }.getOrDefault("")
        return if ("stopped responding" in tail || "ggml-hex: dspqueue" in tail) NPU_STALL else CRASH
    }

    companion object {
        private const val POLL_MS = 50L
        private const val OLD_PROCESS_KILL_MS = 500L
        private const val OLD_PROCESS_LIMIT_MS = 5000L
        private const val SETTLE_MS = 400L
        private const val FORCE_CANCEL_MS = 5000L

        const val CRASH = "Proces silnika został przerwany. Szczegóły są w logu (karta Modele)."
        const val NPU_STALL = "NPU przestało odpowiadać i silnik został zatrzymany. Spróbuj ponownie. " +
            "Jeśli to się powtarza, wyślij log z karty Modele."
    }
}
