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
import android.os.RemoteException
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

sealed interface EngineState {
    data object Idle : EngineState
    data class Running(val stage: String, val step: Int, val total: Int) : EngineState
    data class Done(val songId: String) : EngineState
    data class Composed(val result: Composition) : EngineState
    data class Failed(val message: String) : EngineState
}

/** Strona UI połączenia z [EngineService]. Używać z wątku głównego. */
class EngineClient(private val context: Context) {
    private val _state = MutableStateFlow<EngineState>(EngineState.Idle)
    val state: StateFlow<EngineState> = _state

    private var service: Messenger? = null
    private var connection: ServiceConnection? = null

    /** Zlecenie wysłane dopiero po połączeniu; null, gdy usługa już je przyjęła. */
    private var pending: GenerationRequest? = null
    private var keepLoaded = false

    private val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
        when (msg.what) {
            Msg.PROGRESS -> {
                pending = null
                _state.value = EngineState.Running(
                    msg.data.getString("stage").orEmpty(), msg.data.getInt("step"), msg.data.getInt("total"),
                )
            }
            Msg.DONE -> finish(EngineState.Done(msg.data.getString("id").orEmpty()))
            Msg.COMPOSED -> finish(EngineState.Composed(Composition.from(msg.data)))
            Msg.CANCELLED -> finish(EngineState.Idle)
            Msg.FAILED -> finish(EngineState.Failed(msg.data.getString("error").orEmpty()))
        }
        true
    })

    /** Podpina się do generowania, które trwa od poprzedniego uruchomienia UI. Niczego nie startuje. */
    fun attachIfRunning() = bind(0)

    fun generate(request: GenerationRequest) {
        if (_state.value is EngineState.Running) return
        _state.value = EngineState.Running("load", 0, 0)
        keepLoaded = request.keepLoaded
        pending = request
        if (service != null) {
            deliver()
        } else {
            unbind()
            bind(Context.BIND_AUTO_CREATE)
        }
    }

    fun cancel() {
        if (pending != null && service == null) {
            pending = null
            unbind()
            _state.value = EngineState.Idle
        } else {
            send(Msg.CANCEL)
        }
    }

    fun dismiss() {
        if (_state.value !is EngineState.Running) _state.value = EngineState.Idle
    }

    /** Zwalnia modele trzymane w pamięci. */
    fun release() {
        if (_state.value !is EngineState.Running) unbind()
    }

    /** UI znika; rozpoczęte generowanie trwa dalej w usłudze. */
    fun detach() = unbind()

    private fun bind(flags: Int) {
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                if (connection !== this) return
                service = Messenger(binder)
                send(Msg.REGISTER)
                deliver()
            }

            override fun onServiceDisconnected(name: ComponentName) {
                if (connection !== this) return
                service = null
                // pending != null: proces zginął, zanim przyjął zlecenie; system połączy nas ponownie.
                if (pending == null && _state.value is EngineState.Running) {
                    finish(EngineState.Failed(CRASH))
                }
            }
        }
        connection = c
        if (!context.bindService(Intent(context, EngineService::class.java), c, flags) && flags != 0) {
            finish(EngineState.Failed("Nie udało się uruchomić usługi silnika."))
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

    private fun finish(state: EngineState) {
        pending = null
        if (!keepLoaded || state is EngineState.Failed) unbind()
        _state.value = state
    }

    private fun unbind() {
        connection?.let { runCatching { context.unbindService(it) } }
        connection = null
        service = null
    }

    companion object {
        const val CRASH = "Proces silnika został przerwany. Szczegóły są w logu (karta Modele)."
    }
}
