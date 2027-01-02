package pl.malcerz.acestep.assistant

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.system.Os
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import pl.malcerz.acestep.MainActivity
import pl.malcerz.acestep.Notifications
import pl.malcerz.acestep.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Trzyma asystenta (llama.cpp na NPU) w osobnym procesie ":assistant", jak silnik muzyczny:
 * abort() w ggml przy martwym DSP nie może zamknąć interfejsu. Model zostaje wczytany
 * między pytaniami, dopóki klient jest podpięty; RELEASE i każda awaria kończą proces,
 * bo tylko śmierć procesu pewnie zwalnia sesje NPU i kilka GB RAM-u.
 */
class AssistantService : Service() {
    private val main = Handler(Looper.getMainLooper(), ::handle)
    private val messenger = Messenger(main)
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var wakeLock: PowerManager.WakeLock

    // Tylko wątek główny.
    private var client: Messenger? = null

    /** Numer wiązania z REGISTER; odsyłany w każdej odpowiedzi, patrz [AssistantMsg.BINDING]. */
    private var clientToken = 0L
    private var busy = false
    private var loading = false
    private var generating = false
    private var loadedConfig = ""
    private var loadedModelId = ""
    private var backendInfoRaw = ""
    private var stallLimitMs = 0L

    /**
     * Uchwyt jest używany przez cancel() z wątku głównego w trakcie generate().
     * Żyje do końca procesu, więc nie potrzebuje blokady.
     */
    @Volatile
    private var handle = 0L

    @Volatile
    private var cancelRequested = false

    /** RELEASE w trakcie pracy: po zakończeniu (albo po grace) proces ginie. */
    @Volatile
    private var releaseRequested = false

    /** Ostatnie zgłoszenie asystenta, do logu i watchdoga. */
    @Volatile
    private var lastReport = ""
    @Volatile
    private var lastReportAt = 0L

    // Streaming: wątek roboczy dopisuje, wątek główny wysyła paczki co TOKEN_FLUSH_MS.
    private val tokenLock = Any()
    private val answerBytes = ByteArrayOutputStream()
    private val tokenBuffer = ByteArrayOutputStream()
    private var tokenFlushScheduled = false

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        Os.setenv("HOME", cacheDir.path, true)
        val log = logFile(this).apply { parentFile?.mkdirs() }
        // Po zawieszeniu użytkownik zwykle próbuje ponownie; log tamtej próby musi to przetrwać.
        for (i in KEPT_LOGS downTo 1) oldLog(this, i - 1).renameTo(oldLog(this, i))
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceStep:assistant")
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (busy) cancel() else stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, Notifications.ASSISTANT_ID, notification(),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // SIGKILL zwalnia od razu sesje DSP i pamięć modelu, bez ryzykownych destruktorów.
        Process.killProcess(Process.myPid())
    }

    private fun handle(msg: Message): Boolean {
        when (msg.what) {
            AssistantMsg.REGISTER -> {
                client = msg.replyTo
                clientToken = msg.data.getLong(AssistantMsg.BINDING)
                send(AssistantMsg.HELLO)
                // Podpięcie do pracy z poprzedniego uruchomienia UI: odtwarzamy stan.
                when {
                    loading -> send(AssistantMsg.LOADING, Bundle().apply {
                        putString(AssistantMsg.MODEL_ID, loadedModelId)
                    })
                    handle != 0L -> {
                        sendLoaded()
                        if (generating) send(AssistantMsg.TOKEN, Bundle().apply {
                            putByteArray(AssistantMsg.PIECE, synchronized(tokenLock) { answerBytes.toByteArray() })
                            putBoolean(AssistantMsg.REPLACE, true)
                        })
                    }
                }
            }
            // Polecenia przyjmujemy tylko z bieżącego wiązania; spóźnione z poprzedniego
            // nie mogą ruszyć ani przerwać cudzej pracy. REGISTER zawsze idzie przed nimi.
            AssistantMsg.LOAD -> if (msg.data.getLong(AssistantMsg.BINDING) == clientToken) {
                load(AssistantLoadRequest.from(msg.data))
            }
            AssistantMsg.GENERATE -> if (msg.data.getLong(AssistantMsg.BINDING) == clientToken) {
                generate(AssistantGenerateRequest.from(msg.data))
            }
            AssistantMsg.CANCEL -> if (msg.data.getLong(AssistantMsg.BINDING) == clientToken) cancel()
            AssistantMsg.RELEASE -> if (msg.data.getLong(AssistantMsg.BINDING) == clientToken) release()
            AssistantMsg.STATS -> if (msg.data.getLong(AssistantMsg.BINDING) == clientToken) stats()
            else -> return false
        }
        return true
    }

    private fun load(request: AssistantLoadRequest) {
        if (busy) return
        if (handle != 0L) {
            // Ten sam model na tych samych urządzeniach już siedzi w pamięci.
            if (request.config == loadedConfig) return sendLoaded()
            // Inny model albo urządzenia wymagają nowego procesu; klient zabija ten
            // przed load, więc tu to tylko zabezpieczenie przed cichym użyciem złych wag.
            return die(
                AssistantMsg.FAILED,
                "Asystent ma już wczytany inny model. Spróbuj ponownie.",
            )
        }
        busy = true
        loading = true
        cancelRequested = false
        releaseRequested = false
        loadedModelId = request.modelId
        lastReport = "load ${request.modelId}"
        lastReportAt = SystemClock.elapsedRealtime()
        // Load nie zgłasza postępu: watchdog pilnuje tylko, czy nie wisi w nieskończoność.
        stallLimitMs = LOAD_STALL_MS
        logLine("load: ${request.config}, ${request.modelPath}")
        tick.run()
        if (!wakeLock.isHeld) wakeLock.acquire(WAKE_LOCK_MS)
        worker.execute {
            val outcome = runCatching {
                val created = NativeAssistant.load(
                    request.modelPath.encodeToByteArray(),
                    applicationInfo.nativeLibraryDir.encodeToByteArray(),
                    logFile(this).path.encodeToByteArray(),
                    request.devices.encodeToByteArray(),
                    request.nCtx,
                    request.nThreads,
                )
                check(created != 0L) { "Asystent nie wczytał modelu. Przyczyna jest w logu." }
                handle = created
                val info = NativeAssistant.backendInfo(created).decodeToString()
                info to NativeAssistant.stats(created).decodeToString()
            }
            main.post { finishLoad(request, outcome) }
        }
    }

    private fun finishLoad(request: AssistantLoadRequest, outcome: Result<Pair<String, String>>) {
        busy = false
        loading = false
        main.removeCallbacks(tick)
        main.removeCallbacks(graceOver)
        if (wakeLock.isHeld) wakeLock.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Gdy UI nadal jest podpięte (model w pamięci), usługa żyje dalej jako powiązana.
        stopSelf()
        when {
            releaseRequested -> die(AssistantMsg.RELEASED, null)
            cancelRequested -> die(AssistantMsg.CANCELLED, null)
            else -> outcome.fold(
                onSuccess = { (info, stats) ->
                    loadedConfig = request.config
                    backendInfoRaw = info
                    logLine("load gotowy: ${info.replace('\n', ' ')}")
                    sendLoaded(stats)
                },
                onFailure = { e ->
                    logLine("load błąd: ${e.message}")
                    die(AssistantMsg.FAILED, readable(e))
                },
            )
        }
    }

    private fun generate(request: AssistantGenerateRequest) {
        if (busy) return
        if (handle == 0L) {
            return send(AssistantMsg.FAILED, Bundle().apply {
                putString(AssistantMsg.ERROR, "Model asystenta nie jest wczytany.")
            })
        }
        busy = true
        generating = true
        cancelRequested = false
        releaseRequested = false
        lastReport = "generate"
        lastReportAt = SystemClock.elapsedRealtime()
        stallLimitMs = GENERATE_STALL_MS
        synchronized(tokenLock) {
            answerBytes.reset()
            tokenBuffer.reset()
            tokenFlushScheduled = false
        }
        main.removeCallbacks(tokenFlush)
        logLine("generate: maxTokens=${request.maxTokens}, temp=${request.temperature}, " +
            "topP=${request.topP}, topK=${request.topK}, seed=${request.seed}, " +
            "gramatyka=${request.grammar.length} zn.")
        tick.run()
        if (!wakeLock.isHeld) wakeLock.acquire(WAKE_LOCK_MS)
        val seed = if (request.seed >= 0) request.seed else System.nanoTime()
        worker.execute {
            val outcome = runCatching {
                val raw = NativeAssistant.generate(
                    handle,
                    request.prompt.encodeToByteArray(),
                    request.grammar.encodeToByteArray(),
                    request.maxTokens,
                    request.temperature,
                    request.topP,
                    request.topK,
                    seed,
                    listener,
                )
                if (raw == null) {
                    // Null po anulowaniu; statystyki czyta się wtedy przez stats().
                    val stats = NativeAssistant.stats(handle).decodeToString()
                    if (!cancelRequested && !releaseRequested) {
                        throw IllegalStateException(EMPTY_RESULT)
                    }
                    GenerateOutcome(null, stats)
                } else {
                    GenerateOutcome(raw[0].decodeToString(), raw.getOrNull(1)?.decodeToString().orEmpty())
                }
            }
            main.post { finishGenerate(outcome) }
        }
    }

    private class GenerateOutcome(val text: String?, val stats: String)

    private fun finishGenerate(outcome: Result<GenerateOutcome>) {
        // Ostatnia paczka tokenów ma trafić do UI przed DONE/CANCELLED.
        main.removeCallbacks(tokenFlush)
        flushTokens()
        busy = false
        generating = false
        main.removeCallbacks(tick)
        main.removeCallbacks(graceOver)
        if (wakeLock.isHeld) wakeLock.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (releaseRequested) return die(AssistantMsg.RELEASED, null)
        outcome.fold(
            onSuccess = { result ->
                logLine("generate koniec: " + if (result.text == null) "przerwano" else "gotowe")
                if (result.text == null) {
                    send(AssistantMsg.CANCELLED, Bundle().apply {
                        putString(AssistantMsg.STATS_TEXT, result.stats)
                    })
                } else {
                    send(AssistantMsg.DONE, Bundle().apply {
                        putString(AssistantMsg.TEXT, result.text)
                        putString(AssistantMsg.STATS_TEXT, result.stats)
                    })
                }
            },
            onFailure = { e ->
                logLine("generate błąd: ${e.message}")
                die(AssistantMsg.FAILED, readable(e))
            },
        )
    }

    /** Co sekundę pilnuje, czy asystent w ogóle się odzywa (token albo koniec load). */
    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (!busy) return
            if (SystemClock.elapsedRealtime() - lastReportAt > stallLimitMs) {
                return die(
                    AssistantMsg.FAILED,
                    "Asystent przestał odpowiadać (ostatnio: $lastReport) i został zatrzymany. Spróbuj ponownie.",
                )
            }
            main.postDelayed(this, 1000)
        }
    }

    /**
     * Natywny cancel działa między tokenami (i kawałkami prefillu). W trakcie load
     * nie ma jeszcze uchwytu, więc zostaje zabicie procesu po grace.
     */
    private fun cancel() {
        if (!busy || cancelRequested) return
        cancelRequested = true
        logLine("przerwanie, ostatnio: $lastReport")
        if (handle != 0L) NativeAssistant.cancel(handle)
        notify(notification())
        main.postDelayed(graceOver, CANCEL_GRACE_MS)
    }

    /** Zwolnienie modelu kończy proces; w trakcie pracy najpierw cancel, potem grace. */
    private fun release() {
        if (!busy) return die(AssistantMsg.RELEASED, null)
        if (releaseRequested) return
        releaseRequested = true
        logLine("zwolnienie w trakcie pracy, ostatnio: $lastReport")
        if (handle != 0L) NativeAssistant.cancel(handle)
        main.postDelayed(graceOver, CANCEL_GRACE_MS)
    }

    private val graceOver = Runnable {
        if (busy) die(if (releaseRequested) AssistantMsg.RELEASED else AssistantMsg.CANCELLED, null)
    }

    /** Kończy proces. Jądro zwalnia wtedy sesje NPU i całą pamięć, także gdy asystent wisi. */
    private fun die(what: Int, error: String?) {
        logLine("wymuszone zatrzymanie, ostatnio: $lastReport")
        send(what, Bundle().apply {
            putString(AssistantMsg.ERROR, error)
            putBoolean(AssistantMsg.KILLED, true)
        })
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        Process.killProcess(Process.myPid())
    }

    private fun stats() {
        val current = handle
        if (current == 0L) {
            return send(AssistantMsg.STATS_RESULT, Bundle().apply {
                putString(AssistantMsg.STATS_TEXT, "")
            })
        }
        // W kolejce za bieżącą pracą: statystyki po generate i tak idą z DONE/CANCELLED.
        worker.execute {
            val raw = runCatching { NativeAssistant.stats(current).decodeToString() }.getOrDefault("")
            main.post {
                send(AssistantMsg.STATS_RESULT, Bundle().apply {
                    putString(AssistantMsg.STATS_TEXT, raw)
                })
            }
        }
    }

    private val listener = object : NativeAssistant.Listener {
        override fun onToken(piece: ByteArray): Boolean {
            lastReportAt = SystemClock.elapsedRealtime()
            lastReport = "token"
            synchronized(tokenLock) {
                answerBytes.write(piece)
                tokenBuffer.write(piece)
                if (!tokenFlushScheduled) {
                    tokenFlushScheduled = true
                    main.postDelayed(tokenFlush, TOKEN_FLUSH_MS)
                }
            }
            return !cancelRequested && !releaseRequested
        }
    }

    private val tokenFlush = Runnable { flushTokens() }

    /** Tylko wątek główny. */
    private fun flushTokens() {
        val piece = synchronized(tokenLock) {
            tokenFlushScheduled = false
            tokenBuffer.toByteArray().also { tokenBuffer.reset() }
        }
        if (piece.isEmpty()) return
        send(AssistantMsg.TOKEN, Bundle().apply { putByteArray(AssistantMsg.PIECE, piece) })
    }

    private fun sendLoaded(stats: String? = null) {
        send(AssistantMsg.LOADED, Bundle().apply {
            putString(AssistantMsg.MODEL_ID, loadedModelId)
            putString(AssistantMsg.BACKEND_INFO, backendInfoRaw)
            putBoolean(AssistantMsg.GENERATING, generating)
            if (stats != null) putString(AssistantMsg.STATS_TEXT, stats)
        })
    }

    private fun readable(e: Throwable): String {
        val raw = e.message ?: e.toString()
        return when {
            "brak urządzenia" in raw ->
                "Nie znaleziono urządzeń NPU asystenta ($raw). Szczegóły są w logu asystenta."
            else -> raw
        }
    }

    private fun send(what: Int, data: Bundle = Bundle()) {
        data.putInt(AssistantMsg.PID, Process.myPid())
        data.putLong(AssistantMsg.BINDING, clientToken)
        try {
            client?.send(Message.obtain(null, what).apply { this.data = data })
        } catch (_: RemoteException) {
            client = null
        }
    }

    private fun logLine(text: String) {
        runCatching {
            FileOutputStream(logFile(this), true).use { out ->
                val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                out.write("[app] $time $text\n".encodeToByteArray())
            }
        }
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(): Notification {
        val text = when {
            cancelRequested || releaseRequested -> "Przerywanie…"
            loading -> "Wczytywanie modelu asystenta…"
            generating -> "Asystent pisze odpowiedź…"
            else -> "Asystent"
        }
        return NotificationCompat.Builder(this, Notifications.WORK)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Asystent")
            .setContentText(text)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openApp())
            .addAction(
                0, "Przerwij",
                PendingIntent.getService(
                    this, 2, Intent(this, AssistantService::class.java).setAction(ACTION_CANCEL),
                    PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }

    private fun notify(n: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(Notifications.ASSISTANT_ID, n)
        } catch (_: SecurityException) {
            // Brak zgody na powiadomienia: asystent działa bez nich.
        }
    }

    companion object {
        private const val WAKE_LOCK_MS = 3 * 60 * 60 * 1000L
        private const val CANCEL_GRACE_MS = 3000L
        // Load 4-5 GB z pamięci telefonu nie zgłasza postępu; limit tylko na zawieszenie.
        private const val LOAD_STALL_MS = 10 * 60_000L
        // Dłużej niż limit w ggml-hexagon (60 s), bo on zostawia w logu dokładniejszy opis.
        // Prefill długiego promptu też liczy się do tego czasu, bo pierwszy token idzie po nim.
        private const val GENERATE_STALL_MS = 180_000L
        private const val TOKEN_FLUSH_MS = 50L
        private const val ACTION_CANCEL = "pl.malcerz.acestep.ASSISTANT_CANCEL"
        private const val KEPT_LOGS = 3
        private const val EMPTY_RESULT =
            "Asystent zakończył pracę bez wyniku i bez błędu. Szczegóły są w logu asystenta. Spróbuj ponownie."

        fun logFile(context: Context) = oldLog(context, 0)
        private fun oldLog(context: Context, age: Int) =
            File(context.filesDir, if (age == 0) "logs/assistant.log" else "logs/assistant-$age.log")

        /** Bieżący log i kilka poprzednich, od najstarszego. */
        fun logHistory(context: Context): String = (KEPT_LOGS downTo 0).map { oldLog(context, it) }
            .filter { it.exists() }
            .joinToString("\n") { "===== ${it.name}, ${Date(it.lastModified())} =====\n" + it.readText() }
    }
}
